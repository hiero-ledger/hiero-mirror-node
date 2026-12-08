// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.hiero.mirror.web3.convert.BytesDecoder.decodeErrorString;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_EXECUTING;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.CODE_SUSPENDED;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.COMPLETED_FAILED;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.EXCEPTIONAL_HALT;
import static org.hyperledger.besu.evm.frame.MessageFrame.State.REVERT;
import static org.hyperledger.besu.evm.frame.MessageFrame.Type.CONTRACT_CREATION;

import com.hedera.hapi.streams.CallOperationType;
import com.hedera.hapi.streams.ContractAction;
import com.hedera.hapi.streams.ContractActionType;
import com.hedera.node.app.service.contract.impl.exec.ActionSidecarContentTracer;
import com.hedera.node.app.service.contract.impl.utils.OpcodeUtils;
import jakarta.inject.Named;
import java.util.List;
import java.util.Optional;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.operation.Operation;
import org.hyperledger.besu.evm.operation.Operation.OperationResult;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Collects the call actions of a trace into the {@link ActionContext} of the current request. */
@Named
@NullMarked
public class ActionTracer implements ActionSidecarContentTracer {

    static final ExceptionalHaltReason TIMEOUT_HALT_REASON = new ExceptionalHaltReason() {
        @Override
        public String getDescription() {
            return "Execution timeout exceeded";
        }

        @Override
        public String name() {
            return "TIMEOUT";
        }

        @Override
        public String toString() {
            return name();
        }
    };

    private static final String EXECUTION_REVERTED = "execution reverted";

    @Override
    public List<ContractAction> contractActions() {
        return List.of();
    }

    @Override
    public void sanitizeTracedActions(final MessageFrame frame) {
        // NO-OP
    }

    /**
     * A contract creation that halts outside its init code, such as an address collision or a failed code deposit, is
     * reported only here. Without a halt reason the frame was already finalized after its last opcode.
     */
    @Override
    public void traceAccountCreationResult(final MessageFrame frame, final Optional<ExceptionalHaltReason> haltReason) {
        if (haltReason.isPresent()) {
            finalizeHaltedAction(frame);
        }
    }

    @Override
    public void traceContextEnter(final MessageFrame frame) {
        final var actionContext = actionContext();
        if (actionContext != null) {
            haltIfDeadlineExceeded(actionContext, frame);
        }
    }

    @Override
    public void traceContextReEnter(final MessageFrame frame) {
        final var actionContext = actionContext();
        if (actionContext != null) {
            haltIfDeadlineExceeded(actionContext, frame);
        }
    }

    /** A frame that halts without running code, or that the executor halts from outside, is reported only here. */
    @Override
    public void traceNotExecuting(final MessageFrame child) {
        finalizeHaltedAction(child);
    }

    @Override
    public void traceOriginAction(final MessageFrame frame) {
        final var actionContext = actionContext();
        if (actionContext == null) {
            return;
        }
        haltIfDeadlineExceeded(actionContext, frame);
        addAction(actionContext, frame, frame.getSenderAddress(), topLevelCallType(frame));
    }

    @Override
    public void tracePerOpcode(
            final MessageFrame frame, final long gas, final ExceptionalHaltReason halt, final Operation op) {
        // NO-OP
    }

    @Override
    public void tracePostExecution(final MessageFrame frame, final OperationResult operationResult) {
        final var actionContext = actionContext();
        if (actionContext == null) {
            return;
        }

        final var state = frame.getState();
        if (state == CODE_EXECUTING) {
            if (actionContext.shouldCheckDeadline()) {
                haltIfDeadlineExceeded(actionContext, frame);
            }
            return;
        }
        if (actionContext.isOnlyTopCall() && (state == CODE_SUSPENDED || frame.getDepth() > 0)) {
            return;
        }
        if (state == CODE_SUSPENDED) {
            recordNestedCall(actionContext, frame);
            return;
        }
        finalizeCurrentAction(actionContext, frame);
    }

    @Override
    public void tracePrecompileResult(final MessageFrame frame, final ContractActionType type) {
        final var actionContext = actionContext();
        if (actionContext == null) {
            return;
        }
        haltIfDeadlineExceeded(actionContext, frame);
        if (actionContext.isOnlyTopCall() && frame.getDepth() > 0) {
            return;
        }
        if (!actionContext.hasActionAt(frame.getDepth())) {
            addAction(actionContext, frame, frame.getSenderAddress(), typeEnumFrom(type));
        }
        finalizeCurrentAction(actionContext, frame);
    }

    @Override
    public void traceSuspended(final MessageFrame parent, final MessageFrame child, final CallOperationType opCall) {
        // NO-OP
    }

    private @Nullable ActionContext actionContext() {
        return ContractCallContext.get().getActionContext();
    }

    /**
     * Records the action for {@code frame} as called by {@code from}. The recipient is the address whose code runs,
     * which for {@code DELEGATECALL} and {@code CALLCODE} is not the address whose storage the frame uses. The
     * generated {@link ActionResponse} already has an empty calls list.
     */
    private void addAction(
            final ActionContext actionContext, final MessageFrame frame, final Address from, final TypeEnum type) {
        final long gas = frame.getRemainingGas();
        final var action = new ActionResponse()
                .from(from.toHexString())
                .gas(gas)
                .input(actionContext.hexWithinBudget(frame.getInputData()))
                .to(frame.getContractAddress().toHexString())
                .type(type)
                .value(tinybars(frame.getValue()));
        actionContext.addAction(action, frame.getDepth(), gas);
    }

    /** A timeout halt is set together with {@link ActionContext#isTimedOut()}, so the flag covers it. */
    private boolean burnsFrameGas(final ActionContext actionContext, final MessageFrame frame) {
        if (actionContext.isTimedOut()) {
            return false;
        }
        final var state = frame.getState();
        return state == EXCEPTIONAL_HALT || state == COMPLETED_FAILED;
    }

    private TypeEnum callTypeFromParent(final MessageFrame parent) {
        final var operation = parent.getCurrentOperation();
        if (operation == null) {
            return TypeEnum.UNKNOWN;
        }
        return toTypeEnum(OpcodeUtils.asCallOperationType(operation.getOpcode()));
    }

    private void finalizeCurrentAction(final ActionContext actionContext, final MessageFrame frame) {
        if (!actionContext.hasActionAt(frame.getDepth())) {
            return;
        }
        final var reverted = frame.getState() == REVERT;
        final var outputData = reverted ? frame.getRevertReason().orElse(frame.getOutputData()) : frame.getOutputData();
        final var output = actionContext.hexWithinBudget(outputData);
        actionContext.finalizeAction(
                frame.getDepth(),
                reverted ? EXECUTION_REVERTED : haltError(actionContext, frame),
                gasUsed(actionContext, frame),
                output,
                reverted && output != null ? decodeErrorString(outputData) : null);
    }

    /** Closes the action of a frame the executor halted. A halted frame returns no data, whatever it held before. */
    private void finalizeHaltedAction(final MessageFrame frame) {
        final var actionContext = actionContext();
        if (actionContext == null) {
            return;
        }
        final int depth = frame.getDepth();
        if ((actionContext.isOnlyTopCall() && depth > 0) || !actionContext.hasActionAt(depth)) {
            return;
        }
        actionContext.finalizeAction(
                depth,
                haltError(actionContext, frame),
                gasUsed(actionContext, frame),
                actionContext.hexWithinBudget(Bytes.EMPTY),
                null);
    }

    /**
     * Gas burned by this frame, clamped to the gas recorded when the frame was entered. An exceptional halt consumes
     * the whole frame. A timeout reports only the gas used before the deadline. A revert keeps gas consumed so far.
     */
    private long gasUsed(final ActionContext actionContext, final MessageFrame frame) {
        final long gas = actionContext.getCurrentGas(frame.getDepth());
        if (burnsFrameGas(actionContext, frame)) {
            return gas;
        }
        final long remaining = Math.max(0L, frame.getRemainingGas());
        return Math.max(0L, gas - remaining);
    }

    private @Nullable String haltError(final ActionContext actionContext, final MessageFrame frame) {
        final var halt = frame.getExceptionalHaltReason().orElse(null);
        if (halt != null && halt != ExceptionalHaltReason.NONE) {
            return halt.toString();
        }
        // Besu can clear the halt reason before the frame is finalized. The timeout flag is the record that this
        // call was stopped because the trace deadline passed.
        if (actionContext.isTimedOut()) {
            return TIMEOUT_HALT_REASON.toString();
        }
        return null;
    }

    /** The trace stops at the {@code actions} API response timeout, counted from the start of the request. */
    private void haltIfDeadlineExceeded(final ActionContext actionContext, final MessageFrame frame) {
        if (!actionContext.isDeadlineExceeded()) {
            return;
        }
        actionContext.setTimedOut(true);
        frame.setState(EXCEPTIONAL_HALT);
        frame.setExceptionalHaltReason(Optional.of(TIMEOUT_HALT_REASON));
        // The executor can return without a later finalize callback once the frame is halted.
        final var action = actionContext.getCurrentAction(frame.getDepth());
        if (action != null && !ActionContext.TRUNCATED_ERROR.equals(action.getError())) {
            action.error(TIMEOUT_HALT_REASON.toString());
            if (action.getGasUsed() == null) {
                action.gasUsed(gasUsed(actionContext, frame));
            }
        }
    }

    private void recordNestedCall(final ActionContext actionContext, final MessageFrame frame) {
        final var child = frame.getMessageFrameStack().peek();
        if (child == null) {
            return;
        }
        final var type = callTypeFromParent(frame);
        // A DELEGATECALL frame keeps the sender of the frame that made the call, so its caller is that frame.
        final var from = type == TypeEnum.DELEGATECALL ? frame.getRecipientAddress() : child.getSenderAddress();
        addAction(actionContext, child, from, type);
    }

    /** The frame value in tinybars. A value above the long range can never be transferred, so it is capped. */
    private static long tinybars(final @Nullable Wei value) {
        if (value == null) {
            return 0L;
        }
        return value.fitsLong() ? value.toLong() : Long.MAX_VALUE;
    }

    private TypeEnum toTypeEnum(final CallOperationType callOperationType) {
        return switch (callOperationType) {
            case OP_CALL -> TypeEnum.CALL;
            case OP_CALLCODE -> TypeEnum.CALLCODE;
            case OP_CREATE -> TypeEnum.CREATE;
            case OP_CREATE2 -> TypeEnum.CREATE2;
            case OP_DELEGATECALL -> TypeEnum.DELEGATECALL;
            case OP_STATICCALL -> TypeEnum.STATICCALL;
            case OP_UNKNOWN, UNRECOGNIZED -> TypeEnum.UNKNOWN;
        };
    }

    private TypeEnum topLevelCallType(final MessageFrame frame) {
        // eth_call with an empty `to` is always CREATE. CREATE2 only appears as a nested opcode.
        return frame.getType() == CONTRACT_CREATION ? TypeEnum.CREATE : TypeEnum.CALL;
    }

    private TypeEnum typeEnumFrom(final ContractActionType type) {
        return type == ContractActionType.CREATE ? TypeEnum.CREATE : TypeEnum.CALL;
    }
}

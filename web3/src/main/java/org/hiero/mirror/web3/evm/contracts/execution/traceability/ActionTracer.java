// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.hiero.mirror.web3.convert.BytesDecoder.maybeDecodeSolidityErrorStringToReadableMessage;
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
import java.util.Objects;
import java.util.Optional;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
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

    private static final int BALANCE_OPCODE = 0x31;
    private static final String EXECUTION_REVERTED = "execution reverted";

    @Override
    public List<ContractAction> contractActions() {
        return List.of();
    }

    /** Besu reports a successful contract creation to {@link #traceAccountCreationResult} only for extended tracing. */
    @Override
    public boolean isExtendedTracing() {
        return true;
    }

    @Override
    public void sanitizeTracedActions(final MessageFrame frame) {
        // NO-OP
    }

    /**
     * A contract creation that halts outside its init code, such as an address collision or a failed code deposit, is
     * reported only here. A successful creation was finalized after its last opcode, before the code deposit was
     * charged, so only its gas used is refreshed.
     */
    @Override
    public void traceAccountCreationResult(final MessageFrame frame, final Optional<ExceptionalHaltReason> haltReason) {
        if (haltReason.isPresent()) {
            finalizeHaltedAction(frame);
            return;
        }
        final var actionContext = actionContext();
        actionContext.refreshGasUsed(frame.getDepth(), gasUsed(actionContext, frame));
    }

    @Override
    public void traceContextEnter(final MessageFrame frame) {
        haltIfDeadlineExceeded(actionContext(), frame);
    }

    @Override
    public void traceContextReEnter(final MessageFrame frame) {
        haltIfDeadlineExceeded(actionContext(), frame);
    }

    /** A frame that halts without running code, or that the executor halts from outside, is reported only here. */
    @Override
    public void traceNotExecuting(final MessageFrame child) {
        finalizeHaltedAction(child);
    }

    @Override
    public void traceOriginAction(final MessageFrame frame) {
        final var actionContext = actionContext();
        haltIfDeadlineExceeded(actionContext, frame);
        // A top-level call with an empty `to` is always CREATE. CREATE2 only appears as a nested opcode.
        final var type = frame.getType() == CONTRACT_CREATION ? TypeEnum.CREATE : TypeEnum.CALL;
        addAction(actionContext, frame, frame.getSenderAddress(), type);
    }

    @Override
    public void tracePerOpcode(
            final MessageFrame frame, final long gas, final ExceptionalHaltReason halt, final Operation op) {
        // NO-OP
    }

    @Override
    public void tracePostExecution(final MessageFrame frame, final OperationResult operationResult) {
        // A BALANCE read of an account already loaded in this call never reaches the state that clears the flag.
        if (isBalanceOperation(frame)) {
            ContractCallContext.get().setBalanceCall(false);
        }
        final var actionContext = actionContext();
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

    /**
     * A BALANCE opcode reads the actual balance of an account. Without the flag the state replaces it, with the minimum
     * balance for a payer below it or with a placeholder for a system account, which changes what the contract sees.
     */
    @Override
    public void tracePreExecution(final MessageFrame frame) {
        if (isBalanceOperation(frame)) {
            ContractCallContext.get().setBalanceCall(true);
        }
    }

    @Override
    public void tracePrecompileResult(final MessageFrame frame, final ContractActionType type) {
        final var actionContext = actionContext();
        haltIfDeadlineExceeded(actionContext, frame);
        if (actionContext.isOnlyTopCall() && frame.getDepth() > 0) {
            return;
        }
        if (!actionContext.hasActionAt(frame.getDepth())) {
            final var callType = type == ContractActionType.CREATE ? TypeEnum.CREATE : TypeEnum.CALL;
            addAction(actionContext, frame, frame.getSenderAddress(), callType);
        }
        finalizeCurrentAction(actionContext, frame);
    }

    @Override
    public void traceSuspended(final MessageFrame parent, final MessageFrame child, final CallOperationType opCall) {
        // NO-OP
    }

    /** This tracer runs only for a request that has an {@link ActionContext}. */
    private static ActionContext actionContext() {
        return Objects.requireNonNull(ContractCallContext.get().getActionContext());
    }

    /**
     * Records the action for {@code frame} as called by {@code from}. The recipient is the address whose code runs,
     * which for {@code DELEGATECALL} and {@code CALLCODE} is not the address whose storage the frame uses. The
     * generated {@link ActionResponse} already has an empty calls list.
     */
    private void addAction(
            final ActionContext actionContext, final MessageFrame frame, final Address from, final TypeEnum type) {
        final var action = new ActionResponse()
                .from(from.toHexString())
                .gas(frame.getRemainingGas())
                .input(actionContext.hexWithinBudget(input(frame)))
                .to(frame.getContractAddress().toHexString())
                .type(type)
                .value(tinybars(frame.getValue()));
        actionContext.addAction(action, frame.getDepth());
    }

    private void finalizeCurrentAction(final ActionContext actionContext, final MessageFrame frame) {
        if (!actionContext.hasActionAt(frame.getDepth())) {
            return;
        }
        final boolean reverted = frame.getState() == REVERT;
        final var outputData = reverted ? frame.getRevertReason().orElse(frame.getOutputData()) : frame.getOutputData();
        final var output = actionContext.hexWithinBudget(outputData);
        actionContext.finalizeAction(
                frame.getDepth(),
                reverted ? EXECUTION_REVERTED : haltError(actionContext, frame),
                gasUsed(actionContext, frame),
                output,
                reverted ? revertReason(output) : null);
    }

    /** Closes the action of a frame the executor halted. A halted frame returns no data, whatever it held before. */
    private void finalizeHaltedAction(final MessageFrame frame) {
        final var actionContext = actionContext();
        final int depth = frame.getDepth();
        if (!actionContext.hasActionAt(depth)) {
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
     * the whole frame. A timeout, which also halts the frame, reports only the gas used before the deadline. A revert
     * keeps gas consumed so far.
     */
    private long gasUsed(final ActionContext actionContext, final MessageFrame frame) {
        final long gas = actionContext.getCurrentGas(frame.getDepth());
        if (!actionContext.isTimedOut()
                && (frame.getState() == EXCEPTIONAL_HALT || frame.getState() == COMPLETED_FAILED)) {
            return gas;
        }
        return Math.max(0L, gas - Math.max(0L, frame.getRemainingGas()));
    }

    private @Nullable String haltError(final ActionContext actionContext, final MessageFrame frame) {
        final var halt = frame.getExceptionalHaltReason().orElse(ExceptionalHaltReason.NONE);
        if (halt != ExceptionalHaltReason.NONE) {
            return halt.toString();
        }
        // Besu can clear the halt reason before the frame is finalized, so the timeout flag is the record of it.
        return actionContext.isTimedOut() ? TimeoutHaltReason.TIMEOUT.name() : null;
    }

    /** The trace stops at the {@code actions} API response timeout, counted from the start of the request. */
    private void haltIfDeadlineExceeded(final ActionContext actionContext, final MessageFrame frame) {
        if (!actionContext.isDeadlineExceeded()) {
            return;
        }
        actionContext.setTimedOut(true);
        frame.setState(EXCEPTIONAL_HALT);
        frame.setExceptionalHaltReason(Optional.of(TimeoutHaltReason.TIMEOUT));
        // The executor can return without a later finalize callback once the frame is halted.
        final var action = actionContext.getCurrentAction(frame.getDepth());
        if (action != null && !ActionContext.TRUNCATED_ERROR.equals(action.getError())) {
            action.error(TimeoutHaltReason.TIMEOUT.name());
            if (action.getGasUsed() == null) {
                action.gasUsed(gasUsed(actionContext, frame));
            }
        }
    }

    /**
     * The input of the action. A contract creation frame has no input data and runs its initcode, which holds the
     * deployment bytecode followed by the constructor arguments.
     */
    private static Bytes input(final MessageFrame frame) {
        return frame.getType() == CONTRACT_CREATION ? frame.getCode().getBytes() : frame.getInputData();
    }

    /** Runs twice for every executed opcode, so the opcode is compared instead of the operation name. */
    private static boolean isBalanceOperation(final MessageFrame frame) {
        final var operation = frame.getCurrentOperation();
        return operation != null && operation.getOpcode() == BALANCE_OPCODE;
    }

    private void recordNestedCall(final ActionContext actionContext, final MessageFrame frame) {
        final var child = frame.getMessageFrameStack().peek();
        if (child == null) {
            return;
        }
        final var operation = frame.getCurrentOperation();
        final var type = operation == null
                ? TypeEnum.UNKNOWN
                : toTypeEnum(OpcodeUtils.asCallOperationType(operation.getOpcode()));
        // A DELEGATECALL frame keeps the sender of the frame that made the call, so its caller is that frame.
        final var from = type == TypeEnum.DELEGATECALL ? frame.getRecipientAddress() : child.getSenderAddress();
        addAction(actionContext, child, from, type);
    }

    /** The decoded {@code Error(string)} message of a revert payload, or null when the payload has none. */
    private static @Nullable String revertReason(final @Nullable String output) {
        final var message = maybeDecodeSolidityErrorStringToReadableMessage(output);
        return message.isEmpty() ? null : message;
    }

    /** The frame value in tinybars. A value above the long range can never be transferred, so it is capped. */
    private static long tinybars(final Wei value) {
        return value.fitsLong() ? value.toLong() : Long.MAX_VALUE;
    }

    private static TypeEnum toTypeEnum(final CallOperationType callOperationType) {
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

    /** The halt reason of a frame the trace deadline stopped. */
    enum TimeoutHaltReason implements ExceptionalHaltReason {
        TIMEOUT;

        @Override
        public String getDescription() {
            return TraceTimeoutException.MESSAGE;
        }
    }
}

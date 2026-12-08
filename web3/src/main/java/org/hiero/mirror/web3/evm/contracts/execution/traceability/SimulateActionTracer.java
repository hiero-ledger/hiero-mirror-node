// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import com.hedera.hapi.streams.CallOperationType;
import com.hedera.hapi.streams.ContractAction;
import com.hedera.hapi.streams.ContractActionType;
import com.hedera.node.app.service.contract.impl.exec.ActionSidecarContentTracer;
import jakarta.inject.Named;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.SimulateContext;
import org.hyperledger.besu.crypto.Hash;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Log;
import org.hyperledger.besu.datatypes.LogTopic;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.internal.Words;
import org.hyperledger.besu.evm.operation.Operation;
import org.jspecify.annotations.NullMarked;

// Collects the logs of a simulated call in the order they were emitted: the contract logs, and with trace_transfers
// ERC20
// Transfer logs for value transfers, as Besu's EthTransferLogOperationTracer does for eth_simulateV1.
@Named
@NullMarked
public class SimulateActionTracer implements ActionSidecarContentTracer {

    private static final int LOG0_OPCODE = 0xA0;
    private static final int LOG4_OPCODE = 0xA4;
    private static final int SELFDESTRUCT_OPCODE = 0xFF;
    private static final Address TRANSFER_EVENT_EMITTER =
            Address.fromHexString("0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
    private static final LogTopic TRANSFER_EVENT_TOPIC0 = LogTopic.create(
            Hash.keccak256(Bytes.wrap("Transfer(address,address,uint256)".getBytes(StandardCharsets.UTF_8))));

    @Override
    public List<ContractAction> contractActions() {
        return List.of();
    }

    @Override
    public void sanitizeTracedActions(MessageFrame frame) {
        // NO-OP
    }

    @Override
    public void traceContextEnter(final MessageFrame frame) {
        final var context = simulateContext();
        context.getLogSnapshots().push(context.getLogs().size());
        context.getFrameLogCounts().push(0);
        // CALLCODE and DELEGATECALL run another contract's code in the caller's context, so no value leaves it.
        if (frame.getRecipientAddress().equals(frame.getContractAddress())) {
            addTransferLog(context, frame.getSenderAddress(), frame.getRecipientAddress(), frame.getValue());
        }
    }

    // A frame's final state is only known on exit.
    @Override
    public void traceContextExit(final MessageFrame frame) {
        final var context = simulateContext();
        if (context.getLogSnapshots().isEmpty()) {
            return;
        }

        final boolean succeeded = frame.getState() == MessageFrame.State.COMPLETED_SUCCESS;
        if (succeeded) {
            // A system contract adds its logs without executing an operation.
            addContractLogs(context, frame);
        }
        final int snapshot = context.getLogSnapshots().pop();
        context.getFrameLogCounts().pop();
        if (!succeeded) {
            // A failed frame reverts its own and its sub-calls' logs.
            final var logs = context.getLogs();
            logs.subList(snapshot, logs.size()).clear();
            return;
        }

        // The parent frame receives this frame's logs, which are already in place.
        final var parentLogCounts = context.getFrameLogCounts();
        if (!parentLogCounts.isEmpty()) {
            parentLogCounts.push(parentLogCounts.pop() + frame.getLogs().size());
        }
    }

    @Override
    public void traceNotExecuting(MessageFrame child) {
        // NO-OP
    }

    @Override
    public void traceOriginAction(final MessageFrame frame) {
        // NO-OP
    }

    @Override
    public void tracePerOpcode(MessageFrame frame, long gas, ExceptionalHaltReason halt, Operation op) {
        // NO-OP
    }

    @Override
    public void tracePostExecution(final MessageFrame frame, final Operation.OperationResult operationResult) {
        final var operation = frame.getCurrentOperation();
        if (operation != null && operation.getOpcode() >= LOG0_OPCODE && operation.getOpcode() <= LOG4_OPCODE) {
            addContractLogs(simulateContext(), frame);
        }
    }

    // SELFDESTRUCT sends the originator's whole balance to the beneficiary.
    @Override
    public void tracePreExecution(final MessageFrame frame) {
        final var operation = frame.getCurrentOperation();
        // With an empty stack the operation itself halts, so there is no beneficiary to read.
        if (operation == null || operation.getOpcode() != SELFDESTRUCT_OPCODE || frame.stackSize() == 0) {
            return;
        }
        final var context = simulateContext();
        if (!context.isTraceTransfers()) {
            return;
        }
        final var originator = frame.getRecipientAddress();
        final var beneficiary = Words.toAddress(frame.getStackItem(0));
        final var account = frame.getWorldUpdater().get(originator);
        // A contract that destructs to itself keeps its balance, unlike a call or transfer to itself.
        if (account == null || beneficiary.equals(originator)) {
            return;
        }
        addTransferLog(context, originator, beneficiary, account.getBalance());
    }

    @Override
    public void tracePrecompileResult(MessageFrame frame, ContractActionType type) {
        // NO-OP
    }

    @Override
    public void traceSuspended(MessageFrame parent, MessageFrame child, CallOperationType opCall) {
        // NO-OP
    }

    private static void addContractLogs(final SimulateContext context, final MessageFrame frame) {
        final var frameLogCounts = context.getFrameLogCounts();
        if (frameLogCounts.isEmpty()) {
            return;
        }
        final int known = frameLogCounts.peek();
        final var frameLogs = frame.getLogs();
        final int current = frameLogs.size();
        if (current <= known) {
            return;
        }
        for (int i = known; i < current; i++) {
            context.getLogs().add(frameLogs.get(i));
        }
        frameLogCounts.pop();
        frameLogCounts.push(current);
    }

    private static void addTransferLog(
            final SimulateContext context, final Address sender, final Address recipient, final Wei value) {
        if (!context.isTraceTransfers() || value.compareTo(Wei.ZERO) <= 0) {
            return;
        }
        context.getLogs()
                .add(new Log(
                        TRANSFER_EVENT_EMITTER,
                        value.toBytes(),
                        List.of(TRANSFER_EVENT_TOPIC0, addressTopic(sender), addressTopic(recipient))));
    }

    private static LogTopic addressTopic(final Address address) {
        return LogTopic.create(Bytes32.leftPad(address.getBytes()));
    }

    private static SimulateContext simulateContext() {
        return Objects.requireNonNull(ContractCallContext.get().getSimulateContext());
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.web3.ContextExtension;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.SimulateContext;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.Log;
import org.hyperledger.besu.datatypes.Wei;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.operation.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ContextExtension.class)
class SimulateActionTracerTest {

    private static final Address CONTRACT = Address.fromHexString("0x00000000000000000000000000000000000004d2");
    private static final int LOG0_OPCODE = 0xA0;

    private final SimulateActionTracer simulateActionTracer = new SimulateActionTracer();

    @Test
    void contractLogsAreTheFrameLogsNotCopies() {
        final var anchor = RecordFile.builder().hash("ab".repeat(48)).index(1L).build();
        final var simulateContext = new SimulateContext(anchor, false);
        ContractCallContext.get().setSimulateContext(simulateContext);
        final var frameLogs = new ArrayList<Log>();
        final var frame = frame(frameLogs);

        simulateActionTracer.traceContextEnter(frame);
        frameLogs.add(new Log(CONTRACT, Bytes.EMPTY, List.of()));
        simulateActionTracer.tracePostExecution(frame, null);
        frameLogs.add(new Log(CONTRACT, Bytes.EMPTY, List.of()));
        simulateActionTracer.tracePostExecution(frame, null);
        simulateActionTracer.traceContextExit(frame);

        final var logs = simulateContext.getLogs();
        assertThat(logs).hasSize(2);
        assertThat(logs.get(0)).isSameAs(frameLogs.get(0));
        assertThat(logs.get(1)).isSameAs(frameLogs.get(1));
    }

    private static MessageFrame frame(final List<Log> frameLogs) {
        final var operation = mock(Operation.class);
        when(operation.getOpcode()).thenReturn(LOG0_OPCODE);
        final var frame = mock(MessageFrame.class);
        when(frame.getContractAddress()).thenReturn(CONTRACT);
        when(frame.getCurrentOperation()).thenReturn(operation);
        when(frame.getLogs()).thenReturn(frameLogs);
        when(frame.getRecipientAddress()).thenReturn(CONTRACT);
        when(frame.getSenderAddress()).thenReturn(CONTRACT);
        when(frame.getState()).thenReturn(MessageFrame.State.COMPLETED_SUCCESS);
        when(frame.getValue()).thenReturn(Wei.ZERO);
        return frame;
    }
}

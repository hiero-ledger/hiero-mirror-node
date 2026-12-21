// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.hedera.node.app.service.contract.impl.state.RootProxyWorldUpdater;
import java.time.Instant;
import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

final class TraceMemoryBudgetTest {

    private static TraceMemoryBudget budgetOf(final int maxBytes) {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(maxBytes);
        return new TraceMemoryBudget(properties);
    }

    @Test
    void reservesWithinBudget() {
        // Given
        final var budget = budgetOf(10);

        // When / Then
        assertThat(budget.tryReserve(10)).isTrue();
        assertThat(budget.tryReserve(1)).isFalse();
    }

    @Test
    void rejectsReservationExceedingBudget() {
        // Given
        final var budget = budgetOf(10);

        // When / Then
        assertThat(budget.tryReserve(11)).isFalse();
    }

    @Test
    void releaseFreesReservedBytesForReuse() {
        // Given
        final var budget = budgetOf(10);
        budget.tryReserve(10);

        // When
        budget.release(10);

        // Then
        assertThat(budget.tryReserve(10)).isTrue();
    }

    @Test
    void zeroOrNegativeReservationsAlwaysSucceed() {
        // Given
        final var budget = budgetOf(10);
        budget.tryReserve(10);

        // When / Then
        assertThat(budget.tryReserve(0)).isTrue();
        assertThat(budget.tryReserve(-1)).isTrue();
    }

    @Test
    void dropsExecutionStateBeforeHoldingTheReservation() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var opcodeRequest =
                new OpcodeRequest(new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), false, true, true);
        final var context = new OpcodeContext(opcodeRequest, 0, properties, budget);
        context.addOpcodes(new Opcode().memory(List.of("0x00")));
        context.setRootProxyWorldUpdater(mock(RootProxyWorldUpdater.class));
        context.setActions(
                List.of(ContractAction.builder().callDepth(1).index(0).build()));
        final var httpRequest = new MockHttpServletRequest();
        httpRequest.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpRequest));
        try {
            budget.retainForResponse(context);

            assertThat(context.getRootProxyWorldUpdater()).isNull();
            assertThat(context.getActionsByDepth()).isEmpty();
            assertThat(context.getPrecompileCallCountByDepth()).isEmpty();
            assertThat(budget.tryReserve(117)).isFalse();

            budget.release(httpRequest);
            assertThat(budget.tryReserve(117)).isTrue();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void unlimitedBudgetNeverRejects() {
        // Given
        final var budget = TraceMemoryBudget.unlimited();

        // When / Then
        assertThat(budget.tryReserve(Integer.MAX_VALUE)).isTrue();
    }
}

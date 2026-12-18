// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.service.OpcodeServiceImpl.EXECUTED_OPCODES_METRIC;
import static org.hiero.mirror.web3.service.OpcodeServiceImpl.MEMORY_WORDS_METRIC;
import static org.hiero.mirror.web3.service.OpcodeServiceImpl.STACK_METRIC;
import static org.hiero.mirror.web3.service.OpcodeServiceImpl.STORAGE_METRIC;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.transaction.EthereumTransaction;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.OpcodesProcessingResult;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.EthereumTransactionRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

final class OpcodeServiceImplTest {

    private static final DomainBuilder DOMAIN_BUILDER = new DomainBuilder();
    private static final Validator VALIDATOR =
            Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void metricsAndBudgetAreRecordedEvenWhenTraceFails() {
        // Given
        final var meterRegistry = new SimpleMeterRegistry();
        final var contractDebugService = mock(ContractDebugService.class);
        when(contractDebugService.processOpcodeCall(any(), any())).thenAnswer(invocation -> {
            final OpcodeContext opcodeContext = invocation.getArgument(1);
            opcodeContext.addOpcodes(new Opcode()
                    .memory(Collections.nCopies(3, "0x00"))
                    .stack(Collections.nCopies(2, "0x00"))
                    .storage(Map.of("key", "value")));
            throw new RuntimeException("Simulated trace failure");
        });
        final var fixture = fixture(contractDebugService, meterRegistry, null);

        // When
        assertThatThrownBy(() -> fixture.opcodeService().processOpcodeCall(fixture.request()))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Simulated trace failure");

        // Then
        assertThat(meterRegistry.get(EXECUTED_OPCODES_METRIC).counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(MEMORY_WORDS_METRIC).counter().count()).isEqualTo(3.0);
        assertThat(meterRegistry.get(STACK_METRIC).counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(STORAGE_METRIC).counter().count()).isEqualTo(1.0);
    }

    @Test
    void keepsTheTraceBudgetReservedUntilTheRequestEnds() {
        // Given a budget that fits one captured memory word, and a request whose response has not been written yet.
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var started = budgetFixture(properties, budget);
        final var httpRequest = new MockHttpServletRequest();
        httpRequest.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpRequest));
        try {
            // When the service returns while the response is still in flight.
            started.opcodeService().processOpcodeCall(started.request());

            // Then the shared budget still counts that trace, so another full trace is truncated.
            final var whileResponseIsInFlight = new OpcodeContext(started.request(), 0, properties, budget);
            whileResponseIsInFlight.addOpcodes(new Opcode().memory(List.of("0x00")));
            assertThat(whileResponseIsInFlight.isTruncated()).isTrue();

            budget.release(httpRequest);
            final var afterTheResponseEnds = new OpcodeContext(started.request(), 0, properties, budget);
            afterTheResponseEnds.addOpcodes(new Opcode().memory(List.of("0x00")));
            assertThat(afterTheResponseEnds.isTruncated()).isFalse();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void releasesTheTraceBudgetImmediatelyWhenTheRequestWillNotReleaseIt() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var started = budgetFixture(properties, budget);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        try {
            started.opcodeService().processOpcodeCall(started.request());

            final var next = new OpcodeContext(started.request(), 0, properties, budget);
            next.addOpcodes(new Opcode().memory(List.of("0x00")));
            assertThat(next.isTruncated()).isFalse();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void releasesTheTraceBudgetImmediatelyWhenThereIsNoRequest() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var started = budgetFixture(properties, budget);

        started.opcodeService().processOpcodeCall(started.request());

        final var next = new OpcodeContext(started.request(), 0, properties, budget);
        next.addOpcodes(new Opcode().memory(List.of("0x00")));
        assertThat(next.isTruncated()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "0, 0",
        "9999999999, 0",
        "10000000000, 1",
        // 2^63 - 1, 2^63, 2^63 + 1
        "9223372036854775807, 922337203",
        "9223372036854775808, 922337203",
        "9223372036854775809, 922337203",
        // 2^64 - 1, 2^64, 2^64 + 1
        "18446744073709551615, 1844674407",
        "18446744073709551616, 1844674407",
        "18446744073709551617, 1844674407",
        // Total HBAR supply: 50 billion HBAR
        "50000000000000000000000000000, 5000000000000000000",
        // Largest weibar value that still fits in a tinybar long
        "92233720368547758079999999999, 9223372036854775807",
    })
    void ethereumTransactionValueIsConvertedToTinybars(final BigInteger weibars, final long expectedTinybars) {
        // Two's complement with a leading sign byte, as persisted by the importer, and the unsigned big-endian
        // magnitude, as encoded in RLP. The high bit of the latter must not be read as a sign.
        for (final var encoded : List.of(weibars.toByteArray(), unsigned(weibars))) {
            // When
            final var params = replay(encoded);

            // Then
            assertThat(params.getValue()).isEqualTo(expectedTinybars);
            assertThat(VALIDATOR.validate(params)).isEmpty();
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    void ethereumTransactionMissingValueIsZero(final byte @Nullable [] weibars) {
        // When
        final var params = replay(weibars);

        // Then
        assertThat(params.getValue()).isZero();
        assertThat(VALIDATOR.validate(params)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        // Smallest weibar value whose tinybar amount overflows a long
        "92233720368547758080000000000",
        // Max uint256
        "115792089237316195423570985008687907853269984665640564039457584007913129639935",
    })
    void ethereumTransactionValueOutOfRangeFailsBeforeReplay(final BigInteger weibars) {
        // Given
        final var ethereumTransaction = DOMAIN_BUILDER
                .ethereumTransaction(true)
                .customize(e -> e.value(unsigned(weibars)))
                .get();
        final var contractDebugService = mock(ContractDebugService.class);
        final var fixture = fixture(contractDebugService, new SimpleMeterRegistry(), ethereumTransaction);

        // When, Then
        assertThatThrownBy(() -> fixture.opcodeService().processOpcodeCall(fixture.request()))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("Transaction value of %s weibars exceeds the maximum supported value of %d tinybars"
                        .formatted(weibars, Long.MAX_VALUE));
        verifyNoInteractions(contractDebugService);
    }

    @Test
    void nonEthereumTransactionValueIsContractResultAmount() {
        // Given
        final var contractDebugService = mockContractDebugService();
        final var fixture = fixture(contractDebugService, new SimpleMeterRegistry(), null);

        // When
        fixture.opcodeService().processOpcodeCall(fixture.request());

        // Then
        final var params = capturedParameters(contractDebugService);
        assertThat(params.getValue()).isEqualTo(fixture.contractResult().getAmount());
        assertThat(VALIDATOR.validate(params)).isEmpty();
    }

    private static ContractDebugParameters capturedParameters(final ContractDebugService contractDebugService) {
        final var captor = ArgumentCaptor.forClass(ContractDebugParameters.class);
        verify(contractDebugService).processOpcodeCall(captor.capture(), any());
        return captor.getValue();
    }

    private static Fixture fixture(
            final ContractDebugService contractDebugService,
            final SimpleMeterRegistry meterRegistry,
            final @Nullable EthereumTransaction ethereumTransaction) {
        final var transaction = DOMAIN_BUILDER.transaction().get();
        final var contractResult = DOMAIN_BUILDER.contractResult().get();
        final var transactionRepository = mock(TransactionRepository.class);
        when(transactionRepository.findByPayerAccountIdAndValidStartNsOrderByConsensusTimestampAsc(any(), anyLong()))
                .thenReturn(List.of(transaction));
        final var contractResultRepository = mock(ContractResultRepository.class);
        when(contractResultRepository.findById(transaction.getConsensusTimestamp()))
                .thenReturn(Optional.of(contractResult));
        final var recordFileService = mock(RecordFileService.class);
        when(recordFileService.findByTimestamp(transaction.getConsensusTimestamp()))
                .thenReturn(Optional.empty());
        final var ethereumTransactionRepository = mock(EthereumTransactionRepository.class);
        when(ethereumTransactionRepository.findByConsensusTimestampAndPayerAccountId(anyLong(), any()))
                .thenReturn(Optional.ofNullable(ethereumTransaction));

        final var opcodesProperties = new OpcodesProperties();
        final var opcodeService = new OpcodeServiceImpl(
                recordFileService,
                contractDebugService,
                mock(TransactionExecutionService.class),
                ethereumTransactionRepository,
                transactionRepository,
                contractResultRepository,
                mock(CommonEntityAccessor.class),
                opcodesProperties,
                new TraceMemoryBudget(opcodesProperties),
                meterRegistry);
        opcodeService.init();

        final var request = new OpcodeRequest(
                new TransactionIdParameter(
                        transaction.getPayerAccountId(), Instant.ofEpochSecond(0, transaction.getValidStartNs())),
                true,
                true,
                true);
        return new Fixture(opcodeService, request, contractResult);
    }

    private static Fixture budgetFixture(
            final OpcodesProperties opcodesProperties, final TraceMemoryBudget traceMemoryBudget) {
        final var contractDebugService = mock(ContractDebugService.class);
        when(contractDebugService.processOpcodeCall(any(), any())).thenAnswer(invocation -> {
            final OpcodeContext opcodeContext = invocation.getArgument(1);
            opcodeContext.addOpcodes(new Opcode().memory(List.of("0x00")));
            return new OpcodesProcessingResult(null, Address.ZERO, opcodeContext.getOpcodes());
        });
        final var transaction = DOMAIN_BUILDER.transaction().get();
        final var contractResult = DOMAIN_BUILDER.contractResult().get();
        final var transactionRepository = mock(TransactionRepository.class);
        when(transactionRepository.findByPayerAccountIdAndValidStartNsOrderByConsensusTimestampAsc(any(), anyLong()))
                .thenReturn(List.of(transaction));
        final var contractResultRepository = mock(ContractResultRepository.class);
        when(contractResultRepository.findById(transaction.getConsensusTimestamp()))
                .thenReturn(Optional.of(contractResult));
        final var recordFileService = mock(RecordFileService.class);
        when(recordFileService.findByTimestamp(transaction.getConsensusTimestamp()))
                .thenReturn(Optional.empty());
        final var ethereumTransactionRepository = mock(EthereumTransactionRepository.class);
        when(ethereumTransactionRepository.findByConsensusTimestampAndPayerAccountId(anyLong(), any()))
                .thenReturn(Optional.empty());
        final var meterRegistry = new SimpleMeterRegistry();
        final var opcodeService = new OpcodeServiceImpl(
                recordFileService,
                contractDebugService,
                mock(TransactionExecutionService.class),
                ethereumTransactionRepository,
                transactionRepository,
                contractResultRepository,
                mock(CommonEntityAccessor.class),
                opcodesProperties,
                traceMemoryBudget,
                meterRegistry);
        opcodeService.init();
        final var request = new OpcodeRequest(
                new TransactionIdParameter(
                        transaction.getPayerAccountId(), Instant.ofEpochSecond(0, transaction.getValidStartNs())),
                false,
                true,
                false);
        return new Fixture(opcodeService, request, contractResult);
    }

    private static ContractDebugService mockContractDebugService() {
        final var contractDebugService = mock(ContractDebugService.class);
        when(contractDebugService.processOpcodeCall(any(), any()))
                .thenReturn(new OpcodesProcessingResult(null, Address.ZERO, List.of()));
        return contractDebugService;
    }

    /**
     * Replays an Ethereum transaction holding the given stored value and returns the parameters the service passed to
     * the debug service.
     */
    private static ContractDebugParameters replay(final byte @Nullable [] weibars) {
        final var ethereumTransaction = DOMAIN_BUILDER
                .ethereumTransaction(true)
                .customize(e -> e.value(weibars))
                .get();
        final var contractDebugService = mockContractDebugService();
        final var fixture = fixture(contractDebugService, new SimpleMeterRegistry(), ethereumTransaction);

        fixture.opcodeService().processOpcodeCall(fixture.request());
        return capturedParameters(contractDebugService);
    }

    private static byte[] unsigned(final BigInteger value) {
        final var bytes = value.toByteArray();
        return bytes.length > 1 && bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private record Fixture(OpcodeServiceImpl opcodeService, OpcodeRequest request, ContractResult contractResult) {}
}

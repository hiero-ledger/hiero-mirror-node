// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.DUPLICATE_TRANSACTION_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INSUFFICIENT_GAS_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.SUCCESS_VALUE;
import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.assertj.core.api.AssertionsForClassTypes.catchThrowable;
import static org.assertj.core.api.InstanceOfAssertFactories.collection;
import static org.hiero.mirror.web3.convert.BytesDecoder.hexToBytes;
import static org.hiero.mirror.web3.state.Utils.DEFAULT_KEY;
import static org.hiero.mirror.web3.state.Utils.convertToInstant;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.node.transaction.TransactionReceipt;
import com.hedera.hapi.node.transaction.TransactionRecord;
import com.hedera.node.app.service.contract.impl.exec.ActionSidecarContentTracer;
import com.hedera.node.app.service.contract.impl.utils.ConversionUtils;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.workflows.standalone.TransactionExecutor;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.state.spi.ReadableKVState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.ContextExtension;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionTracer;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.MirrorOperationActionTracer;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeActionTracer;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.SimulateActionTracer;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.ContractTransactionHashRepository;
import org.hiero.mirror.web3.repository.projections.ContractTransactionHashLookup;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.service.model.CallServiceParameters.CallType;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.state.core.MapWritableKVState;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.state.keyvalue.AliasesReadableKVState;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.web3j.generated.NestedCalls;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith({ContextExtension.class, MockitoExtension.class})
class TransactionExecutionServiceTest {
    private static final Long DEFAULT_GAS = 50000L;

    @Mock
    private AccountReadableKVState accountReadableKVState;

    @Mock
    private AliasesReadableKVState aliasesReadableKVState;

    @Mock
    private ContractResultRepository contractResultRepository;

    @Mock
    private ContractTransactionHashRepository contractTransactionHashRepository;

    @Mock
    private OpcodeActionTracer opcodeActionTracer;

    @Mock
    private ActionTracer actionTracer;

    @Mock
    private MirrorOperationActionTracer mirrorOperationActionTracer;

    @Mock
    private SimulateActionTracer simulateActionTracer;

    @Mock
    private TransactionExecutor transactionExecutor;

    @Mock
    private TransactionExecutorFactory transactionExecutorFactory;

    private TransactionExecutionService transactionExecutionService;

    private CommonProperties commonProperties;

    private EvmProperties evmProperties;

    private static Stream<Arguments> provideCallData() {
        return Stream.of(Arguments.of(HEX_PREFIX), Arguments.of(NestedCalls.BINARY));
    }

    @BeforeEach
    void setUp() {
        commonProperties = CommonProperties.getInstance();
        var systemEntity = new SystemEntity(commonProperties);
        evmProperties = new EvmProperties();
        transactionExecutionService = new TransactionExecutionService(
                accountReadableKVState,
                actionTracer,
                aliasesReadableKVState,
                commonProperties,
                contractResultRepository,
                contractTransactionHashRepository,
                evmProperties,
                mirrorOperationActionTracer,
                opcodeActionTracer,
                simulateActionTracer,
                systemEntity,
                transactionExecutorFactory);
        when(transactionExecutorFactory.get()).thenReturn(transactionExecutor);
    }

    @ParameterizedTest
    @ValueSource(strings = "0x0000000000000000000000000000000000000000")
    void testExecuteContractCallSuccess(String senderAddressHex) {
        // Given
        ContractCallContext.get()
                .setOpcodeContext(new OpcodeContext(
                        new OpcodeRequest(
                                new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), true, false, false),
                        0,
                        new OpcodesProperties()));

        // Mock the SingleTransactionRecord and TransactionRecord
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        // Simulate SUCCESS status in the receipt
        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);

        // Mock the transactionRecord to return the contract call result
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);

        final var senderAddress = Address.fromHexString(senderAddressHex);
        // Mock the executor to return a List with the mocked SingleTransactionRecord
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionReceipt.status()).thenReturn(SUCCESS);

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, senderAddress);

        // When
        var result = transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.gasUsed()).isEqualTo(DEFAULT_GAS);
        assertThat(result.functionResult().errorMessage()).isNull();
        verify(transactionExecutor)
                .execute(any(TransactionBody.class), any(Instant.class), eq(new ActionSidecarContentTracer[] {
                    opcodeActionTracer
                }));
    }

    @Test
    void testExecuteUsesActionTracerWhenActionContextPresent() {
        // Given
        ContractCallContext.get().setActionContext(new ActionContext());

        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);

        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, Address.ZERO);

        // When
        var result = transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.gasUsed()).isEqualTo(DEFAULT_GAS);
        verify(transactionExecutor)
                .execute(any(TransactionBody.class), any(Instant.class), eq(new ActionSidecarContentTracer[] {
                    actionTracer
                }));
    }

    @Test
    void testExecuteUsesMirrorOperationTracerByDefault() {
        // Given
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);

        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, Address.ZERO);

        // When
        var result = transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.gasUsed()).isEqualTo(DEFAULT_GAS);
        verify(transactionExecutor)
                .execute(any(TransactionBody.class), any(Instant.class), eq(new ActionSidecarContentTracer[] {
                    mirrorOperationActionTracer
                }));
    }

    @Test
    void executeUsesHistoricalGetConsensusTimeFromContext() {
        final var consensusNanos = 1_786_518_658_483_854_104L;
        final var params = ContractExecutionParameters.builder()
                .block(BlockType.of("39156482"))
                .callData(new byte[0])
                .callType(CallType.ETH_CALL)
                .gas(DEFAULT_GAS)
                .gasPrice(0L)
                .isEstimate(false)
                .isStatic(true)
                .receiver(Address.fromHexString("0x1234"))
                .sender(Address.ZERO)
                .value(0)
                .build();
        ContractCallContext.get().setCallServiceParameters(params);
        ContractCallContext.get().setTimestamp(Optional.of(consensusNanos));

        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);
        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        final var consensusTime = ArgumentCaptor.forClass(Instant.class);
        when(transactionExecutor.execute(
                        any(TransactionBody.class), consensusTime.capture(), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        transactionExecutionService.execute(params, DEFAULT_GAS);

        assertThat(consensusTime.getValue()).isEqualTo(convertToInstant(consensusNanos));
    }

    @Test
    void executeIgnoresBlockOverrideTimeForConsensusInstant() {
        final var consensusNanos = 1_786_518_658_483_854_104L;
        final var params = ContractExecutionParameters.builder()
                .block(BlockType.of("39156482"))
                .callData(new byte[0])
                .callType(CallType.ETH_CALL)
                .gas(DEFAULT_GAS)
                .gasPrice(0L)
                .isEstimate(false)
                .isStatic(true)
                .receiver(Address.fromHexString("0x1234"))
                .sender(Address.ZERO)
                .value(0)
                .build();
        final var ctx = ContractCallContext.get();
        ctx.setCallServiceParameters(params);
        ctx.setTimestamp(Optional.of(consensusNanos));
        final long overrideSeconds = consensusNanos / DomainUtils.NANOS_PER_SECOND + 30;
        ctx.setBlockOverride(BlockOverride.builder().time(overrideSeconds).build());

        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);
        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        final var consensusTime = ArgumentCaptor.forClass(Instant.class);
        when(transactionExecutor.execute(
                        any(TransactionBody.class), consensusTime.capture(), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        transactionExecutionService.execute(params, DEFAULT_GAS);

        assertThat(consensusTime.getValue()).isEqualTo(convertToInstant(consensusNanos));
    }

    @Test
    void executeUsesHistoricalConsensusEndFromRecordFile() {
        final var consensusEndNanos = 1_786_518_658_483_854_104L;
        final var recordFile = RecordFile.builder()
                .consensusEnd(consensusEndNanos)
                .index(39156482L)
                .build();

        final var params = ContractExecutionParameters.builder()
                .block(BlockType.of("39156482"))
                .callData(new byte[0])
                .callType(CallType.ETH_CALL)
                .gas(DEFAULT_GAS)
                .gasPrice(0L)
                .isEstimate(false)
                .isStatic(true)
                .receiver(Address.fromHexString("0x1234"))
                .sender(Address.ZERO)
                .value(0)
                .build();
        ContractCallContext.get().setCallServiceParameters(params);
        ContractCallContext.get().setBlockSupplier(() -> recordFile);
        // Explicitly NOT setting timestamp - should fall back to recordFile.getConsensusEnd()

        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);
        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        final var consensusTime = ArgumentCaptor.forClass(Instant.class);
        final var body = ArgumentCaptor.forClass(TransactionBody.class);
        when(transactionExecutor.execute(
                        body.capture(), consensusTime.capture(), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        transactionExecutionService.execute(params, DEFAULT_GAS);

        final var expected = convertToInstant(consensusEndNanos);
        assertThat(consensusTime.getValue()).isEqualTo(expected);
    }

    @Test
    void executePrefersConsensusTimestampOverPreviousBlockTimestampOnHourBoundary() {
        final var consensusNanos = 3600L * 1_000_000_000L;
        final var params = ContractExecutionParameters.builder()
                .block(BlockType.of("39156482"))
                .callData(new byte[0])
                .callType(CallType.ETH_CALL)
                .gas(DEFAULT_GAS)
                .gasPrice(0L)
                .isEstimate(false)
                .isStatic(true)
                .receiver(Address.fromHexString("0x1234"))
                .sender(Address.ZERO)
                .value(0)
                .build();
        ContractCallContext.get().setCallServiceParameters(params);
        ContractCallContext.get().setTimestamp(Optional.of(consensusNanos - 1));
        final var opcodeContext = new OpcodeContext(
                new OpcodeRequest(new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), false, false, false),
                0,
                new OpcodesProperties());
        ContractCallContext.get().setOpcodeContext(opcodeContext);

        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);
        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        final var consensusTime = ArgumentCaptor.forClass(Instant.class);
        when(transactionExecutor.execute(
                        any(TransactionBody.class), consensusTime.capture(), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        transactionExecutionService.execute(params, DEFAULT_GAS);

        assertThat(consensusTime.getValue()).isEqualTo(convertToInstant(consensusNanos - 1));
    }

    @ParameterizedTest
    @CsvSource({
        "0x08c379a000000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000000000000000000000000000000000000013536f6d6520726576657274206d65737361676500000000000000000000000000,CONTRACT_REVERT_EXECUTED,Some revert message, INVALID_NFT_ID",
        "INVALID_TOKEN_ID,CONTRACT_REVERT_EXECUTED,'', INVALID_TOKEN_NFT_SERIAL_NUMBER",
        "0x,INVALID_TOKEN_ID,'', TOKEN_REFERENCE_LIST_SIZE_LIMIT_EXCEEDED"
    })
    @SuppressWarnings("unused")
    void testExecuteContractCallFailureWithErrorMessageAndChildTransactionErrors(
            final String errorMessage,
            final ResponseCodeEnum responseCode,
            final String detail,
            final ResponseCodeEnum childResponseCode) {
        // Given
        // Mock the SingleTransactionRecord and TransactionRecord
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        var childSingleTransactionRecord = mock(SingleTransactionRecord.class);
        var childTransactionRecord = mock(TransactionRecord.class);
        var childTransactionReceipt = mock(TransactionReceipt.class);

        when(transactionReceipt.status()).thenReturn(responseCode);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        when(childTransactionReceipt.status()).thenReturn(childResponseCode);
        when(childTransactionRecord.receiptOrThrow()).thenReturn(childTransactionReceipt);
        when(childSingleTransactionRecord.transactionRecord()).thenReturn(childTransactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(transactionRecord.contractCallResult()).thenReturn(contractFunctionResult);
        when(contractFunctionResult.errorMessage()).thenReturn(errorMessage);

        // Mock the executor to return a List with the mocked SingleTransactionRecord
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord, childSingleTransactionRecord));
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
        when(transactionReceipt.status()).thenReturn(responseCode);

        when(childSingleTransactionRecord.transactionRecord()).thenReturn(childTransactionRecord);
        when(childTransactionReceipt.status()).thenReturn(childResponseCode);
        when(childSingleTransactionRecord.transactionRecord()).thenReturn(childTransactionRecord);

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, Address.ZERO);

        // Then
        assertThatThrownBy(() -> transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS))
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessageContaining(responseCode.name())
                .hasFieldOrPropertyWithValue("detail", detail)
                .hasFieldOrProperty("childTransactionErrors")
                .extracting("childTransactionErrors")
                .asInstanceOf(collection(String.class))
                .containsExactly(childResponseCode.protoName());
    }

    @ParameterizedTest
    @CsvSource({
        "0x,CONTRACT_REVERT_EXECUTED,'', SUCCESS",
        "0x,CONTRACT_REVERT_EXECUTED,'', REVERTED_SUCCESS",
        "0x,SUCCESS,'', REVERTED_SUCCESS"
    })
    @ExtendWith(OutputCaptureExtension.class)
    @SuppressWarnings("unused")
    void testExecuteContractCallWithChildTransactionErrors(
            final String errorMessage,
            final ResponseCodeEnum responseCode,
            final String detail,
            final ResponseCodeEnum childResponseCode,
            final CapturedOutput capturedOutput) {
        // Given
        // Mock the SingleTransactionRecord and TransactionRecord
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        var childSingleTransactionRecord = mock(SingleTransactionRecord.class);
        var childTransactionRecord = mock(TransactionRecord.class);
        var childTransactionReceipt = mock(TransactionReceipt.class);

        when(transactionReceipt.status()).thenReturn(responseCode);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        when(childTransactionReceipt.status()).thenReturn(childResponseCode);
        when(childTransactionRecord.receiptOrThrow()).thenReturn(childTransactionReceipt);
        when(childSingleTransactionRecord.transactionRecord()).thenReturn(childTransactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);

        // Mock the executor to return a List with the mocked SingleTransactionRecord
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord, childSingleTransactionRecord));
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
        when(transactionReceipt.status()).thenReturn(responseCode);

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, Address.ZERO);

        // Then
        if (responseCode != SUCCESS) {
            when(contractFunctionResult.errorMessage()).thenReturn(errorMessage);
            when(transactionRecord.contractCallResult()).thenReturn(contractFunctionResult);

            assertThatThrownBy(() -> transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS))
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessageContaining(responseCode.name())
                    .hasFieldOrPropertyWithValue("detail", detail)
                    .hasFieldOrProperty("childTransactionErrors")
                    .extracting("childTransactionErrors")
                    .asInstanceOf(collection(String.class))
                    .isEmpty();
        } else {
            when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);
            // Mock the transactionRecord to return the contract call result
            when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);
            when(transactionRecord.receipt()).thenReturn(transactionReceipt);

            // When
            var result = transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS);

            // Then
            assertThat(result).isNotNull();
            assertThat(result.gasUsed()).isEqualTo(DEFAULT_GAS);
            assertThat(result.functionResult().errorMessage()).isNull();
        }
        // Validate no logs were produced
        assertThat(capturedOutput.getOut()).doesNotContain("childTransactionErrors");
    }

    @Test
    void executeReturnsFailedResultWhenCollectingActionTrace() {
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);
        var contractFunctionResult = mock(ContractFunctionResult.class);

        when(transactionReceipt.status()).thenReturn(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionRecord.contractCallResult()).thenReturn(contractFunctionResult);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        ContractCallContext.get().setActionContext(new ActionContext());

        var result =
                transactionExecutionService.execute(buildServiceParams(false, HEX_PREFIX, Address.ZERO), DEFAULT_GAS);

        assertThat(result).isNotNull();
        assertThat(result.responseCodeEnum()).isEqualTo(ResponseCodeEnum.CONTRACT_REVERT_EXECUTED);
    }

    @SuppressWarnings("unused")
    @Test
    void testExecuteContractCallFailureOnPreChecks() {
        // Given
        // Mock the SingleTransactionRecord and TransactionRecord
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(transactionReceipt.status()).thenReturn(ResponseCodeEnum.INVALID_ACCOUNT_ID);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        // Mock the executor to return a List with the mocked SingleTransactionRecord
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));

        var callServiceParameters = buildServiceParams(false, HEX_PREFIX, Address.ZERO);

        // Then
        assertThatThrownBy(() -> transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS))
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessageContaining(ResponseCodeEnum.INVALID_ACCOUNT_ID.name());
    }

    @ParameterizedTest
    @MethodSource("provideCallData")
    void testExecuteContractCreateSuccess(String callDataHex) {
        // Given
        ContractCallContext.get()
                .setOpcodeContext(new OpcodeContext(
                        new OpcodeRequest(
                                new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), true, false, false),
                        0,
                        new OpcodesProperties()));

        // Mock the SingleTransactionRecord and TransactionRecord
        var singleTransactionRecord = mock(SingleTransactionRecord.class);
        var transactionRecord = mock(TransactionRecord.class);
        var transactionReceipt = mock(TransactionReceipt.class);

        when(transactionReceipt.status()).thenReturn(SUCCESS);
        when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

        var contractFunctionResult = mock(ContractFunctionResult.class);
        when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);

        // Mock the transactionRecord to return the contract call result
        when(transactionRecord.contractCreateResultOrThrow()).thenReturn(contractFunctionResult);

        // Mock the executor to return a List with the mocked SingleTransactionRecord
        when(transactionExecutor.execute(
                        any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                .thenReturn(List.of(singleTransactionRecord));
        when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
        when(transactionRecord.receipt()).thenReturn(transactionReceipt);
        when(transactionReceipt.status()).thenReturn(SUCCESS);

        var callServiceParameters = buildServiceParams(true, callDataHex, Address.ZERO);

        // When
        var result = transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.gasUsed()).isEqualTo(DEFAULT_GAS);
        assertThat(result.functionResult().errorMessage()).isNull();
    }

    @Nested
    class MaxGasAllowanceLimits {

        @Test
        void roundsDownContractCallGasToMaxGasLimit() {
            var bodyCaptor = ArgumentCaptor.forClass(TransactionBody.class);
            when(transactionExecutor.execute(
                            bodyCaptor.capture(), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                    .thenReturn(List.of(successfulCallRecord()));

            var params = buildServiceParams(false, HEX_PREFIX, Address.ZERO);
            transactionExecutionService.execute(params, evmProperties.getMaxGasLimit() + 1);

            assertThat(bodyCaptor.getValue().contractCall().gas()).isEqualTo(evmProperties.getMaxGasLimit());
        }

        @Test
        void roundsDownContractCreateGasToMaxGasLimit() {
            var bodyCaptor = ArgumentCaptor.forClass(TransactionBody.class);
            when(transactionExecutor.execute(
                            bodyCaptor.capture(), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                    .thenReturn(List.of(successfulCreateRecord()));

            var params = buildServiceParams(true, HEX_PREFIX, Address.ZERO);
            transactionExecutionService.execute(params, evmProperties.getMaxGasLimit() + 1);

            assertThat(bodyCaptor.getValue().contractCreateInstance().gas()).isEqualTo(evmProperties.getMaxGasLimit());
        }

        @Test
        void usesConfiguredMaxGasAllowanceForEthereumTransaction() {
            var bodyCaptor = ArgumentCaptor.forClass(TransactionBody.class);
            when(transactionExecutor.execute(
                            bodyCaptor.capture(), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                    .thenReturn(List.of(successfulCallRecord()));

            var params = ContractDebugParameters.builder()
                    .block(BlockType.LATEST)
                    .callData(hexToBytes(HEX_PREFIX))
                    .consensusTimestamp(1L)
                    .ethereumData(new byte[] {0x01})
                    .gas(DEFAULT_GAS)
                    .receiver(Address.fromHexString("0x1234"))
                    .sender(Address.ZERO)
                    .value(0)
                    .build();

            transactionExecutionService.execute(params, Long.MAX_VALUE);

            var allowance = bodyCaptor.getValue().ethereumTransaction().maxGasAllowance();
            assertThat(allowance).isEqualTo(evmProperties.getMaxGasAllowance()).isNotEqualTo(Long.MAX_VALUE);
        }

        private SingleTransactionRecord successfulCallRecord() {
            var functionResult =
                    ContractFunctionResult.newBuilder().gasUsed(DEFAULT_GAS).build();
            var receipt = TransactionReceipt.newBuilder().status(SUCCESS).build();
            var record = TransactionRecord.newBuilder()
                    .receipt(receipt)
                    .contractCallResult(functionResult)
                    .build();
            return new SingleTransactionRecord(
                    Transaction.newBuilder().build(),
                    record,
                    List.of(),
                    new SingleTransactionRecord.TransactionOutputs(null));
        }

        private SingleTransactionRecord successfulCreateRecord() {
            var functionResult =
                    ContractFunctionResult.newBuilder().gasUsed(DEFAULT_GAS).build();
            var receipt = TransactionReceipt.newBuilder().status(SUCCESS).build();
            var record = TransactionRecord.newBuilder()
                    .receipt(receipt)
                    .contractCreateResult(functionResult)
                    .build();
            return new SingleTransactionRecord(
                    Transaction.newBuilder().build(),
                    record,
                    List.of(),
                    new SingleTransactionRecord.TransactionOutputs(null));
        }
    }

    private static Instant toInstant(final Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.seconds(), timestamp.nanos());
    }

    private CallServiceParameters buildServiceParams(
            boolean isContractCreate, String callDataHex, final Address senderAddress) {
        return buildServiceParams(isContractCreate, callDataHex, senderAddress, CallType.ETH_CALL);
    }

    private CallServiceParameters buildServiceParams(
            boolean isContractCreate, String callDataHex, final Address senderAddress, CallType callType) {
        return ContractExecutionParameters.builder()
                .block(BlockType.LATEST)
                .callData(hexToBytes(callDataHex))
                .callType(callType)
                .gas(DEFAULT_GAS)
                .gasPrice(0L)
                .isEstimate(callType == CallType.ETH_ESTIMATE_GAS)
                .isStatic(true)
                .receiver(isContractCreate ? Address.ZERO : Address.fromHexString("0x1234"))
                .sender(senderAddress)
                .value(0)
                .build();
    }

    @Nested
    class InMemoryCommits {

        private static final long BALANCE = 1_000_000L;
        private static final long FEE = 1_000L;
        private static final long NONCE = 5L;
        private static final Address SENDER_ADDRESS =
                Address.fromHexString("0x00000000000000000000000000000000000003e9");
        private static final long SENDER_NUM = 1001L;

        private MapWritableKVState<AccountID, Account> accounts;

        @Mock
        private ReadableKVState<AccountID, Account> backingAccounts;

        private Account sender;

        private AccountID senderId;

        @BeforeEach
        void setup() {
            senderId = AccountID.newBuilder()
                    .shardNum(commonProperties.getShard())
                    .realmNum(commonProperties.getRealm())
                    .accountNum(SENDER_NUM)
                    .build();
            sender = Account.newBuilder()
                    .accountId(senderId)
                    .key(DEFAULT_KEY)
                    .tinybarBalance(BALANCE)
                    .ethereumNonce(NONCE)
                    .build();
            accounts = new MapWritableKVState<>(TokenService.NAME, AccountReadableKVState.STATE_ID, backingAccounts);
            when(accountReadableKVState.get(senderId)).thenReturn(sender);
        }

        @ParameterizedTest
        @CsvSource({"SUCCESS, 50000", "CONTRACT_REVERT_EXECUTED, 30000", "INSUFFICIENT_GAS, 0"})
        void executeLeavesExecutorCommitsUnmanaged(final ResponseCodeEnum status, final long gasUsed) {
            // Given
            executorChargesFeeAndReturns(status, gasUsed);

            // When
            catchThrowable(() -> transactionExecutionService.execute(params(), DEFAULT_GAS));

            // Then the fee the executor committed stays, and execute neither rolls it back nor increments the nonce.
            assertThat(accounts.get(senderId).tinybarBalance()).isEqualTo(BALANCE - FEE);
            assertThat(accounts.get(senderId).ethereumNonce()).isEqualTo(NONCE);
        }

        @Test
        void laterTransactionReadsSenderAsEarlierTransactionLeftIt() {
            // Given a sender that is hollow in the database, so each transaction completes it in the write cache
            final var hollow = Account.newBuilder()
                    .accountId(senderId)
                    .tinybarBalance(BALANCE)
                    .ethereumNonce(NONCE)
                    .build();
            when(accountReadableKVState.get(senderId)).thenReturn(hollow);
            final var balances = new ArrayList<Long>();
            executorReturns(SUCCESS, 50_000L, () -> {
                balances.add(accounts.get(senderId).tinybarBalance());
                chargeFee();
            });

            // When
            catchThrowable(() -> transactionExecutionService.execute(params(), DEFAULT_GAS));
            catchThrowable(() -> transactionExecutionService.execute(params(), DEFAULT_GAS));

            // Then the second transaction starts from the balance the first one left, not from the database
            assertThat(balances).isEqualTo(List.of(BALANCE, BALANCE - FEE));
        }

        /** Mimics Hedera charging the payer and committing the root state, then returns a record with the result. */
        private void executorChargesFeeAndReturns(final ResponseCodeEnum status, final long gasUsed) {
            executorReturns(status, gasUsed, this::chargeFee);
        }

        private void executorReturns(final ResponseCodeEnum status, final long gasUsed, final Runnable sideEffect) {
            final var transactionRecord = TransactionRecord.newBuilder()
                    .receipt(TransactionReceipt.newBuilder().status(status).build())
                    .contractCallResult(
                            ContractFunctionResult.newBuilder().gasUsed(gasUsed).build())
                    .build();
            final var singleTransactionRecord = mock(SingleTransactionRecord.class);
            when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);
            when(transactionExecutor.execute(
                            any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                    .thenAnswer(_ -> {
                        sideEffect.run();
                        return List.of(singleTransactionRecord);
                    });
        }

        private void chargeFee() {
            accounts.put(
                    senderId, sender.copyBuilder().tinybarBalance(BALANCE - FEE).build());
            accounts.commit();
        }

        private CallServiceParameters params() {
            return buildServiceParams(false, HEX_PREFIX, SENDER_ADDRESS);
        }
    }

    @Nested
    class InvalidSenderNegativeTest {

        private static Stream<Arguments> invalidSenderAddress() {
            return Stream.of(
                    Arguments.of(Address.fromHexString("0x1234")),
                    Arguments.of(Address.fromHexString("0x627306090abab3a6e1400e9345bc60c78a8bef57")));
        }

        @BeforeEach
        void setup() {
            // Mock the SingleTransactionRecord and TransactionRecord
            var singleTransactionRecord = mock(SingleTransactionRecord.class);
            var transactionRecord = mock(TransactionRecord.class);
            var transactionReceipt = mock(TransactionReceipt.class);

            // Simulate SUCCESS status in the receipt
            when(transactionReceipt.status()).thenReturn(SUCCESS);
            when(transactionRecord.receiptOrThrow()).thenReturn(transactionReceipt);
            when(singleTransactionRecord.transactionRecord()).thenReturn(transactionRecord);

            var contractFunctionResult = mock(ContractFunctionResult.class);
            when(contractFunctionResult.gasUsed()).thenReturn(DEFAULT_GAS);
            when(contractFunctionResult.contractCallResult()).thenReturn(Bytes.EMPTY);

            // Mock the transactionRecord to return the contract call result
            when(transactionRecord.contractCallResultOrThrow()).thenReturn(contractFunctionResult);

            // Mock the executor to return a List with the mocked SingleTransactionRecord
            when(transactionExecutor.execute(
                            any(TransactionBody.class), any(Instant.class), any(ActionSidecarContentTracer[].class)))
                    .thenReturn(List.of(singleTransactionRecord));
        }

        @MockitoSettings(strictness = Strictness.LENIENT)
        @ParameterizedTest
        @MethodSource("invalidSenderAddress")
        void testExecuteContractCallInvalidSender(final Address senderAddress) {
            // Given
            if (ConversionUtils.isLongZero(senderAddress)) {
                when(accountReadableKVState.get(any())).thenReturn(null);
            } else {
                when(aliasesReadableKVState.get(any())).thenReturn(null);
                when(accountReadableKVState.get(any())).thenReturn(mock(Account.class));
            }

            var callServiceParameters = buildServiceParams(false, HEX_PREFIX, senderAddress);

            // Then
            assertThatThrownBy(() -> transactionExecutionService.execute(callServiceParameters, DEFAULT_GAS))
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(PAYER_ACCOUNT_NOT_FOUND.name());
        }

        @MockitoSettings(strictness = Strictness.LENIENT)
        @ParameterizedTest
        @EnumSource(CallType.class)
        void testExecuteContractCallSenderIsSmartContract(CallType callType) {
            // Given
            final var sender = Address.fromHexString("0x627306090abab3a6e1400e9345bc60c78a8bef57");
            final var accountID = AccountID.newBuilder().accountNum(12_345L).build();
            final var account = Account.newBuilder()
                    .accountId(accountID)
                    .smartContract(true)
                    .key(DEFAULT_KEY)
                    .build();

            final var aliasKey = ProtoBytes.newBuilder()
                    .value(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(
                            sender.getBytes().toArrayUnsafe()))
                    .build();

            when(aliasesReadableKVState.get(aliasKey)).thenReturn(accountID);
            when(accountReadableKVState.get(accountID)).thenReturn(account);

            final var functionResult =
                    ContractFunctionResult.newBuilder().gasUsed(DEFAULT_GAS).build();
            final var receipt = TransactionReceipt.newBuilder().status(SUCCESS).build();
            final var record = TransactionRecord.newBuilder()
                    .receipt(receipt)
                    .contractCallResult(functionResult)
                    .build();
            final var transaction = Transaction.newBuilder().build();
            final var outputs = new SingleTransactionRecord.TransactionOutputs(null);
            final var singleRecord = new SingleTransactionRecord(transaction, record, List.of(), outputs);

            when(transactionExecutor.execute(any(), any(), any())).thenReturn(List.of(singleRecord));

            final var params = buildServiceParams(false, HEX_PREFIX, sender, callType);
            final var result = transactionExecutionService.execute(params, DEFAULT_GAS);
            // Then
            assertThat(result).isNotNull();
            assertThat(result.responseCodeEnum()).isEqualTo(SUCCESS);
        }

        @MockitoSettings(strictness = Strictness.LENIENT)
        @Test
        void testExecuteContractCallInvalidSenderContract() {
            // Given
            final var sender = Address.fromHexString("0x1234");
            final var accountID = AccountID.newBuilder().accountNum(12_345L).build();
            final var account = Account.newBuilder()
                    .accountId(accountID)
                    .smartContract(true)
                    .key(DEFAULT_KEY)
                    .build();

            final var aliasKey = ProtoBytes.newBuilder()
                    .value(com.hedera.pbj.runtime.io.buffer.Bytes.wrap(
                            sender.getBytes().toArrayUnsafe()))
                    .build();

            when(aliasesReadableKVState.get(aliasKey)).thenReturn(accountID);
            when(accountReadableKVState.get(accountID)).thenReturn(account);

            final var functionResult =
                    ContractFunctionResult.newBuilder().gasUsed(DEFAULT_GAS).build();
            final var receipt = TransactionReceipt.newBuilder().status(SUCCESS).build();
            final var record = TransactionRecord.newBuilder()
                    .receipt(receipt)
                    .contractCallResult(functionResult)
                    .build();
            final var transaction = Transaction.newBuilder().build();
            final var outputs = new SingleTransactionRecord.TransactionOutputs(null);
            final var singleRecord = new SingleTransactionRecord(transaction, record, List.of(), outputs);

            when(transactionExecutor.execute(any(), any(), any())).thenReturn(List.of(singleRecord));

            final var params = buildServiceParams(false, HEX_PREFIX, sender);
            // Then
            assertThatThrownBy(() -> transactionExecutionService.execute(params, DEFAULT_GAS))
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(PAYER_ACCOUNT_NOT_FOUND.name());
        }
    }

    @Nested
    @MockitoSettings(strictness = Strictness.LENIENT)
    class ResolveContractTransactionHash {

        private static final DomainBuilder DOMAIN_BUILDER = new DomainBuilder();

        @Test
        void prefersGenuineExecutionOverLaterFailure() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            final var executed = lookup(1L, DOMAIN_BUILDER.entityId().getId(), CONTRACT_REVERT_EXECUTED_VALUE);
            final var failure = lookup(2L, 0L, INSUFFICIENT_PAYER_BALANCE_VALUE);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of(failure, executed));
            when(contractResultRepository.findLatestExecutedTimestamp(any(), any()))
                    .thenReturn(Optional.of(1L));

            assertThat(resolve(hash).getConsensusTimestamp()).isEqualTo(1L);
        }

        @Test
        void prefersFailedContractCreateOverLaterFailure() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            final var failedCreate = lookup(1L, 0L, CONTRACT_REVERT_EXECUTED_VALUE);
            final var failure = lookup(2L, 0L, INSUFFICIENT_PAYER_BALANCE_VALUE);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of(failure, failedCreate));
            when(contractResultRepository.findLatestExecutedTimestamp(any(), any()))
                    .thenReturn(Optional.of(1L));

            assertThat(resolve(hash).getConsensusTimestamp()).isEqualTo(1L);
        }

        @Test
        void prefersSuccessWithoutCheckingExecution() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            final long contractId = DOMAIN_BUILDER.entityId().getId();
            final var success = lookup(1L, contractId, SUCCESS_VALUE);
            final var laterRevert = lookup(2L, contractId, CONTRACT_REVERT_EXECUTED_VALUE);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of(success, laterRevert));

            assertThat(resolve(hash).getConsensusTimestamp()).isEqualTo(1L);
            verify(contractResultRepository, never()).findLatestExecutedTimestamp(any(), any());
        }

        @Test
        void fallsBackToLatestWhenNothingExecuted() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            final var insufficientGas = lookup(1L, 0L, INSUFFICIENT_GAS_VALUE);
            final var duplicate = lookup(2L, 0L, DUPLICATE_TRANSACTION_VALUE);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of(duplicate, insufficientGas));

            assertThat(resolve(hash).getConsensusTimestamp()).isEqualTo(2L);
        }

        @Test
        void treatsNullTransactionResultAsNonSuccessful() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            final var nullResult = new ContractTransactionHashLookupRecord(
                    2L, 0L, DOMAIN_BUILDER.entityId().getId(), null);
            final var other = lookup(1L, 0L, INSUFFICIENT_PAYER_BALANCE_VALUE);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of(nullResult, other));

            assertThat(resolve(hash).getConsensusTimestamp()).isEqualTo(2L);
        }

        @Test
        void throwsWhenHashIsUnknown() {
            final var hash = DOMAIN_BUILDER.bytes(32);
            when(contractTransactionHashRepository.findAllByHash(hash)).thenReturn(List.of());
            final var parameter = new TransactionHashParameter(org.apache.tuweni.bytes.Bytes.of(hash));

            assertThatThrownBy(() -> transactionExecutionService.resolveContractTransactionHash(parameter))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessage("Contract transaction hash not found: " + parameter);
        }

        private ContractTransactionHashLookup resolve(final byte[] hash) {
            return transactionExecutionService.resolveContractTransactionHash(
                    new TransactionHashParameter(org.apache.tuweni.bytes.Bytes.of(hash)));
        }

        private ContractTransactionHashLookupRecord lookup(
                final long consensusTimestamp, final long entityId, final int transactionResult) {
            return new ContractTransactionHashLookupRecord(
                    consensusTimestamp, entityId, DOMAIN_BUILDER.entityId().getId(), transactionResult);
        }

        private record ContractTransactionHashLookupRecord(
                long consensusTimestamp, long entityId, long payerAccountId, Integer transactionResult)
                implements ContractTransactionHashLookup {
            @Override
            public long getConsensusTimestamp() {
                return consensusTimestamp;
            }

            @Override
            public long getEntityId() {
                return entityId;
            }

            @Override
            public long getPayerAccountId() {
                return payerAccountId;
            }

            @Override
            public Integer getTransactionResult() {
                return transactionResult;
            }
        }
    }
}

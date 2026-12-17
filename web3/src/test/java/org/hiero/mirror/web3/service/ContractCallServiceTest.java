// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_EXECUTION_EXCEPTION;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_NEGATIVE_VALUE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_CONTRACT_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;
import static org.hiero.mirror.common.util.DomainUtils.toEvmAddress;
import static org.hiero.mirror.web3.convert.BytesDecoder.hexToBytes;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.exception.BlockNumberNotFoundException.UNKNOWN_BLOCK_NUMBER;
import static org.hiero.mirror.web3.service.ContractCallService.EVM_INVOCATION_METRIC;
import static org.hiero.mirror.web3.service.ContractCallService.GAS_LIMIT_METRIC;
import static org.hiero.mirror.web3.service.ContractCallService.GAS_USED_METRIC;
import static org.hiero.mirror.web3.service.ContractCallService.TAG_BLOCK;
import static org.hiero.mirror.web3.service.ContractCallService.TAG_TYPE;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_CALL;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_ESTIMATE_GAS;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.ECDSA_KEY;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.ESTIMATE_GAS_ERROR_MESSAGE;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.EVM_V_34_BLOCK;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.TRANSACTION_GAS_LIMIT;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.isWithinExpectedGasRange;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.longValueOf;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.common.collect.Range;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.services.utils.EntityIdUtils;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.math.BigInteger;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.base.utility.CommonUtils;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.CallServiceParameters.CallType;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.service.utils.BinaryGasEstimator;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.utils.BytecodeUtils;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.viewmodel.StorageEntry;
import org.hiero.mirror.web3.web3j.generated.ERCTestContract;
import org.hiero.mirror.web3.web3j.generated.EthCall;
import org.hiero.mirror.web3.web3j.generated.State;
import org.hiero.mirror.web3.web3j.generated.StorageContract;
import org.hiero.mirror.web3.web3j.generated.StorageRefund;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.utils.Numeric;

@RequiredArgsConstructor
final class ContractCallServiceTest extends ContractCallServicePrecompileHistoricalTest {

    private static final int HBAR_EQUIV = 30_000;
    private static final int HISTORICAL_CENT_EQUIV = 100_000;
    private static final String INTERNAL_DETAIL = "Internal state failure: org.example.PrivateState key=123";
    private static final int LATEST_CENT_EQUIV = 1_000_000;
    private static final long SECONDS_PER_HOUR = 3_600L;

    private final BinaryGasEstimator binaryGasEstimator;
    private final ExchangeRateUpdater exchangeRateUpdater;
    private final RecordFileService recordFileService;
    private final TransactionExecutionService transactionExecutionService;
    private final TransactionExecutorFactory transactionExecutorFactory;
    private final Web3Properties web3Properties;

    @MockitoSpyBean
    private AccountReadableKVState accountReadableKVState;

    private static Stream<BlockType> provideBlockTypes() {
        return Stream.of(
                BlockType.EARLIEST,
                BlockType.of("safe"),
                BlockType.of("pending"),
                BlockType.of("finalized"),
                BlockType.LATEST);
    }

    private static Stream<Arguments> provideCustomBlockTypes() {
        return Stream.of(
                Arguments.of(BlockType.of("0x1"), HEX_PREFIX, false),
                Arguments.of(
                        BlockType.of("0x100"),
                        "0x0000000000000000000000000000000000000000000000000000000000000004",
                        true));
    }

    private static Stream<Arguments> ercPrecompileCallTypeArgumentsProvider() {
        List<Long> gasLimits = List.of(15_000_000L, 34_000L);

        return Arrays.stream(CallType.values())
                .flatMap(callType -> gasLimits.stream().map(gasLimit -> Arguments.of(callType, gasLimit)));
    }

    private static Stream<Arguments> provideParametersForErcPrecompileExceptionalHalt() {
        return Stream.of(Arguments.of(CallType.ETH_CALL, 1), Arguments.of(CallType.ETH_ESTIMATE_GAS, 2));
    }

    @BeforeEach
    void setUp() {}

    @Test
    void callWithoutDataToAddressWithNoBytecodeReturnsEmptyResult() {
        // Given
        final var receiver = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var serviceParameters = getContractExecutionParameters(HEX_PREFIX, receiverAddress);

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo(HEX_PREFIX);
        assertGasLimit(serviceParameters);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void pureCall() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var payer = accountEntityWithEvmAddressPersist();
        accountBalancePersist(payer, payer.getCreatedTimestamp());
        testWeb3jService.setSender(toAddress(payer.toEntityId()).toHexString());
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear(); // Clear it as the contract deploy increases the gas limit metric

        // When
        final var result = contract.call_multiplySimpleNumbers().send();

        // Then
        assertThat(result).isEqualTo(BigInteger.valueOf(4L));
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @ParameterizedTest
    @MethodSource("provideBlockTypes")
    void pureCallWithBlock(BlockType blockType) throws Exception {
        // Given
        domainBuilder
                .recordFile()
                .customize(recordFileBuilder -> recordFileBuilder.index(blockType.number()))
                .persist();

        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_multiplySimpleNumbers();
        meterRegistry.clear(); // Clear it as the contract deploy increases the gas limit metric

        // When
        if (blockType.number() < EVM_V_34_BLOCK) { // Before the block the data did not exist yet
            contract.setDefaultBlockParameter(DefaultBlockParameter.valueOf(BigInteger.valueOf(blockType.number())));
            testWeb3jService.setBlockType(blockType);
            assertThatThrownBy(functionCall::send)
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INVALID_CONTRACT_ID.name());
        } else {
            assertThat(functionCall.send()).isEqualTo(BigInteger.valueOf(4L));
            assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
        }

        // Then
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @ParameterizedTest
    @MethodSource("provideCustomBlockTypes")
    void pureCallWithCustomBlock(BlockType blockType, String expectedResponse, boolean checkGas) throws Exception {
        // we need entities present before the block timestamp of the custom block because we won't find them
        // when searching against the custom block timestamp
        // Given
        domainBuilder
                .recordFile()
                .customize(recordFileBuilder -> recordFileBuilder.index(blockType.number()))
                .persist();

        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);

        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_multiplySimpleNumbers();
        meterRegistry.clear(); // Clear it as the contract deploy increases the gas limit metric

        // Then
        if (blockType.number() < EVM_V_34_BLOCK) { // Before the block the data did not exist yet
            contract.setDefaultBlockParameter(DefaultBlockParameter.valueOf(BigInteger.valueOf(blockType.number())));
            testWeb3jService.setBlockType(blockType);
            assertThatThrownBy(functionCall::send)
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INVALID_CONTRACT_ID.name());

        } else {
            // Then
            assertThat(functionCall.send()).isEqualTo(new BigInteger(expectedResponse.substring(2), 16));

            if (checkGas) {
                assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
            }
        }

        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void pureCallWithOutOfRangeCustomBlockThrowsException() {
        // Given
        final var invalidBlock = BlockType.of("0x2540BE3FF");
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_multiplySimpleNumbers();
        meterRegistry.clear(); // Clear it as the contract deploy increases the gas limit metric
        contract.setDefaultBlockParameter(DefaultBlockParameter.valueOf(BigInteger.valueOf(invalidBlock.number())));
        testWeb3jService.setBlockType(invalidBlock);

        // Then
        assertThatThrownBy(functionCall::send)
                .isInstanceOf(BlockNumberNotFoundException.class)
                .hasMessage(UNKNOWN_BLOCK_NUMBER);
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void estimateGasForPureCall() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);

        // When
        final var functionCall = contract.send_multiplySimpleNumbers();

        // Then
        verifyEthCallAndEstimateGas(functionCall, contract);
    }

    /**
     * If we make a contract call with the zero address (0x0) set as the recipient in the contractExecutionParameters,
     * Hedera treats this as a contract creation request rather than a function call. The contract is then initialized
     * using the contractCallData, which should contain the compiled bytecode of the contract. If contractCallData is
     * empty (0x0), the contract will be deployed without any functions(no fallback function as well, which is called
     * when the contract is called without specifying a function or when non-existent function is specified.) in its
     * bytecode. Respectively, any call to the contract will fail with CONTRACT_BYTECODE_EMPTY, indicating that the
     * contract exists, but does not have any executable logic.
     */
    @Test
    void estimateGasWithoutReceiver() {
        final var payer = accountEntityPersist();
        final var receiverAddress = Address.ZERO;

        final var contract = testWeb3jService.deployWithoutPersist(ERCTestContract::deploy);
        final var contractCallData = contract.getContractBinary();

        final var serviceParametersEthCall = getContractExecutionParameters(
                contractCallData, toAddress(payer.toEntityId()), receiverAddress, 0L, ETH_CALL);

        final var actualGasUsed = gasUsedAfterExecution(serviceParametersEthCall);
        final var serviceParametersEstimateGas = getContractExecutionParameters(
                contractCallData, toAddress(payer.toEntityId()), receiverAddress, 0L, ETH_ESTIMATE_GAS);

        // When
        final var result = contractExecutionService
                .processCall(serviceParametersEstimateGas, _ -> {})
                .result();
        final var estimatedGasUsed = longValueOf.applyAsLong(result);

        // Then
        assertThat(isWithinExpectedGasRange(estimatedGasUsed, actualGasUsed))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGasUsed, actualGasUsed)
                .isTrue();
    }

    @Test
    void viewCall() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_returnStorageData().send();

        // Then
        assertThat(result).isEqualTo("test");
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void estimateGasForViewCall() {
        // Given
        final var payer = accountEntityWithEvmAddressPersist();
        accountBalancePersist(payer, payer.getCreatedTimestamp());
        testWeb3jService.setSender(toAddress(payer.toEntityId()).toHexString());
        final var contract = testWeb3jService.deploy(EthCall::deploy);

        // When
        final var functionCall = contract.send_returnStorageData();

        // Then
        verifyEthCallAndEstimateGas(functionCall, contract);
    }

    @Test
    void transferFunds() {
        // Given
        final var sender = accountEntityWithEvmAddressAndSufficientBalancePersist();
        final var receiver = accountEntityWithEvmAddressPersist();
        final var senderAddress = getAliasAddressFromEntity(sender);
        final var receiverAddress = getAliasAddressFromEntity(receiver);

        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var serviceParameters = getContractExecutionParameters(HEX_PREFIX, receiverAddress, senderAddress, 7L);
        final var estimateGasParameters =
                getContractExecutionParameters(HEX_PREFIX, receiverAddress, senderAddress, 7L, ETH_ESTIMATE_GAS);

        // When
        final var executionResult =
                assertDoesNotThrow(() -> contractExecutionService.processCall(serviceParameters, _ -> {}));
        final var estimatedGasUsed = assertDoesNotThrow(
                        () -> contractExecutionService.processCall(estimateGasParameters, _ -> {}))
                .gasUsed();

        // Then
        assertGasLimit(serviceParameters);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
        assertThat(isWithinExpectedGasRange(estimatedGasUsed, executionResult.gasUsed()))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGasUsed, executionResult.gasUsed())
                .isTrue();
    }

    @Test
    void transferFundsWithIntrinsicGasLimit() {
        // Given
        final var sender = accountEntityWithEvmAddressAndSufficientBalancePersist();
        final var receiver = accountEntityWithEvmAddressPersist();
        final var senderAddress = toAddress(sender.toEntityId());
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var intrinsicGasLimit = 21_000L;

        final var serviceParameters = contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, senderAddress, receiverAddress, ETH_CALL, 7L)
                .gas(intrinsicGasLimit)
                .build();
        final var estimateGasParameters = contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, senderAddress, receiverAddress, ETH_ESTIMATE_GAS, 7L)
                .gas(intrinsicGasLimit)
                .build();

        // When
        final var executionResult =
                assertDoesNotThrow(() -> contractExecutionService.processCall(serviceParameters, _ -> {}));
        final var estimatedGasUsed = assertDoesNotThrow(
                        () -> contractExecutionService.processCall(estimateGasParameters, _ -> {}))
                .gasUsed();

        // Then
        assertGasLimit(serviceParameters);
        assertThat(executionResult.gasUsed()).isEqualTo(intrinsicGasLimit);
        assertThat(isWithinExpectedGasRange(estimatedGasUsed, executionResult.gasUsed()))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGasUsed, executionResult.gasUsed())
                .isTrue();
    }

    @Test
    void estimateGasRejectsSafetyMarginAboveMaximumGasLimit() {
        final var sender = accountEntityWithEvmAddressAndSufficientBalancePersist();
        final var receiver = accountEntityWithEvmAddressPersist();
        final var estimate = contractExecutionParametersBuilder(
                        BlockType.LATEST,
                        HEX_PREFIX,
                        toAddress(sender.toEntityId()),
                        getAliasAddressFromEntity(receiver),
                        ETH_ESTIMATE_GAS,
                        7L)
                .gas(21_000L)
                .build();
        final var originalMaxGasLimit = evmProperties.getMaxGasLimit();
        try {
            evmProperties.setMaxGasLimit(21_000L);
            assertThatThrownBy(() -> contractExecutionService
                            .processCall(estimate, _ -> {})
                            .result())
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(ResponseCodeEnum.MAX_GAS_LIMIT_EXCEEDED.name());
        } finally {
            evmProperties.setMaxGasLimit(originalMaxGasLimit);
        }
    }

    @Test
    void balanceCallToNonSystemAccount() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var account = accountEntityWithEvmAddressPersist();
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_getAccountBalance(
                        getAliasAddressFromEntity(account).toHexString())
                .send();

        // Then
        assertThat(result).isEqualTo(BigInteger.valueOf(account.getBalance()));
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void balanceCallToSystemAccountReturnsZero() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var systemAccount = systemAccountEntityWithEvmAddressPersist();
        final var systemAccountAddress = CommonUtils.hex(toEvmAddress(systemAccount.toEntityId()));
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_getAccountBalance(systemAccountAddress).send();

        // Then
        assertThat(result).isEqualTo(BigInteger.ZERO);
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void balanceCallToSystemAccountViaAliasReturnsBalance() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var systemAccount = systemAccountEntityWithEvmAddressPersist();
        final var systemAccountAddress =
                Bytes.wrap(systemAccount.getEvmAddress()).toHexString();
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_getAccountBalance(systemAccountAddress).send();

        // Then
        assertThat(result).isEqualTo(BigInteger.valueOf(systemAccount.getBalance()));
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void balanceCallToContractReturnsBalance() throws Exception {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result =
                contract.call_getAccountBalance(contract.getContractAddress()).send();

        // Then
        assertThat(result.longValue()).isNotZero();
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void estimateGasForBalanceCallToContract() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var functionCall = contract.send_getAccountBalance(contract.getContractAddress());

        // Then
        verifyEthCallAndEstimateGas(functionCall, contract);
        assertGasLimit(ETH_ESTIMATE_GAS, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void testRevertDetailMessage() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var functionCall = contract.send_testRevert();

        // Then
        assertThatThrownBy(functionCall::send)
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessage(CONTRACT_REVERT_EXECUTED.name())
                .hasFieldOrPropertyWithValue("detail", "Custom revert message")
                .hasFieldOrPropertyWithValue(
                        "data",
                        "0x08c379a000000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000000000000000000000000000000000000015437573746f6d20726576657274206d6573736167650000000000000000000000");
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void nonExistingFunctionCallWithFallback() {
        // Given
        final var contract = testWeb3jService.deploy(ERCTestContract::deploy);
        meterRegistry.clear();
        final var serviceParameters =
                getContractExecutionParameters("0x12345678", Address.fromHexString(contract.getContractAddress()));

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo(HEX_PREFIX);
        assertGasLimit(serviceParameters);
    }

    @Test
    void ethCallWithValueAndSenderWithoutAlias() {
        // Given
        final var receiverEntity = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiverEntity);
        final var payer = accountEntityPersist(); // Account without alias

        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, toAddress(payer.toEntityId()), receiverAddress, ETH_CALL, 10L);

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo(HEX_PREFIX);
        assertGasLimit(serviceParameters);
    }

    @Test
    void ethCallWithValueAndNotExistingSenderAddress() {
        // Given
        final var receiverEntity = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiverEntity);
        final var notExistingAccountAddress = toAddress(domainBuilder.entityId());
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, notExistingAccountAddress, receiverAddress, ETH_CALL, 10L);

        // Then
        assertThatThrownBy(() -> contractExecutionService
                        .processCall(serviceParameters, _ -> {})
                        .result())
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessage(PAYER_ACCOUNT_NOT_FOUND.name());

        assertGasLimit(serviceParameters);
    }

    @Test
    void ethCallWithValueAndSenderWithoutKey() {
        // Given
        final var receiverEntity = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiverEntity);
        final var senderEntity = accountEntityPersistCustomizable(e -> e.key(null));
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, toAddress(senderEntity.toEntityId()), receiverAddress, ETH_CALL, 10L);

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo(HEX_PREFIX);
        assertGasLimit(serviceParameters);
    }

    @Test
    void ethCallWithValueAndSenderContractSucceeds() {
        // Given
        final var receiverEntity = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiverEntity);
        final var contractAddress = toAddress(accountEntityPersistCustomizable(e -> e.type(EntityType.CONTRACT))
                .toEntityId());
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, contractAddress, receiverAddress, ETH_CALL, 10L);

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo(HEX_PREFIX);
        assertGasLimit(serviceParameters);
    }

    @Test
    void invalidFunctionSig() {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        final var wrongFunctionSignature = "0x12345678";
        final var serviceParameters = getContractExecutionParameters(
                wrongFunctionSignature, Address.fromHexString(contract.getContractAddress()));

        // Then
        assertThatThrownBy(() -> contractExecutionService
                        .processCall(serviceParameters, _ -> {})
                        .result())
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessage(CONTRACT_REVERT_EXECUTED.name())
                .hasFieldOrPropertyWithValue("data", HEX_PREFIX);

        assertGasLimit(serviceParameters);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @Test
    void transferNegative() {
        // Given
        final var receiver = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var payer = accountEntityWithEvmAddressPersist();
        accountBalancePersist(payer, payer.getCreatedTimestamp());
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, toAddress(payer.toEntityId()), receiverAddress, ETH_CALL, -5L);
        // Then
        assertThatThrownBy(() -> contractExecutionService
                        .processCall(serviceParameters, _ -> {})
                        .result())
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessage(CONTRACT_NEGATIVE_VALUE.name());
        assertGasLimit(serviceParameters);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transferExceedsBalance(boolean validatePayerBalance) {
        // Given
        evmProperties.setValidatePayerBalance(validatePayerBalance);
        final var receiver = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var senderEntity = accountEntityWithEvmAddressPersist();
        final var senderAddress = getAliasAddressFromEntity(senderEntity);
        final var value = senderEntity.getBalance() + 5L;
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, senderAddress, receiverAddress, ETH_CALL, value);
        // Then
        if (validatePayerBalance) {
            assertThatThrownBy(() -> contractExecutionService
                            .processCall(serviceParameters, _ -> {})
                            .result())
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INSUFFICIENT_PAYER_BALANCE.name());
        } else {
            assertDoesNotThrow(() -> contractExecutionService
                    .processCall(serviceParameters, _ -> {})
                    .result());
        }
        assertGasLimit(serviceParameters);
        evmProperties.setValidatePayerBalance(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transferFromEmptySenderWithoutPayerBalanceValidation(final boolean longZeroSender) {
        // Given
        evmProperties.setValidatePayerBalance(false);
        final var receiverAddress = getAliasAddressFromEntity(accountEntityWithEvmAddressPersist());
        final var sender = accountEntityPersistCustomizable(e -> e.balance(0L));
        final var senderAddress = longZeroSender ? toAddress(sender.toEntityId()) : getAliasAddressFromEntity(sender);
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, HEX_PREFIX, senderAddress, receiverAddress, ETH_CALL, 5L);

        // Then
        assertDoesNotThrow(() -> contractExecutionService.processCall(serviceParameters, _ -> {}));
        assertGasLimit(serviceParameters);
        evmProperties.setValidatePayerBalance(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transferExceedsBalanceHistorical(boolean validatePayerBalance) {
        // Given
        evmProperties.setValidatePayerBalance(validatePayerBalance);

        final var blockNumber = 150L;
        final var historicalRange = setUpHistoricalContext(blockNumber);
        final var receiver = accountEntityPersistHistoricalCustomizable(historicalRange, e -> {});
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var senderEntity = accountEntityPersistHistoricalCustomizable(historicalRange, e -> {});
        final var senderAddress = getAliasAddressFromEntity(senderEntity);
        final var value = senderEntity.getBalance() + 5L;
        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.of("0x96"), HEX_PREFIX, senderAddress, receiverAddress, ETH_CALL, value);
        // Then
        if (validatePayerBalance) {
            assertThatThrownBy(() -> contractExecutionService
                            .processCall(serviceParameters, _ -> {})
                            .result())
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INSUFFICIENT_PAYER_BALANCE.name());
        } else {
            assertDoesNotThrow(() -> contractExecutionService
                    .processCall(serviceParameters, _ -> {})
                    .result());
        }
        assertGasLimit(serviceParameters);
        evmProperties.setValidatePayerBalance(true);
        final var counter = meterRegistry.find(EVM_INVOCATION_METRIC).counters().stream()
                .findFirst()
                .get();
        assertThat(counter.getId().getTag(TAG_BLOCK)).isEqualTo(YearMonth.now().toString());
    }

    @Test
    void transferThruContract() throws Exception {
        // Given
        final var receiver = accountEntityWithEvmAddressPersist();
        final var receiverAddress = getAliasAddressFromEntity(receiver);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var payer = accountEntityWithEvmAddressAndSufficientBalancePersist();
        accountBalancePersist(payer, payer.getCreatedTimestamp());
        meterRegistry.clear();
        testWeb3jService.setSender(toAddress(payer.toEntityId()).toHexString());
        // When
        contract.send_transferHbarsToAddress(receiverAddress.toHexString(), BigInteger.TEN)
                .send();
        // Then
        assertThat(testWeb3jService.getTransactionResult()).isEqualTo(HEX_PREFIX);
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    /**
     * Hollow-account creation prices the synthetic crypto create with {@code ExchangeRateManager.activeRate}.
     * {@link ExchangeRateUpdater} keeps that in-memory rate on the latest file, while the gas conversion reads the
     * exchange-rate file from state at the block. A historical call must follow the block file even after the
     * in-memory rate moves.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Native secp256k1 DLL not available on Windows")
    void historicalHollowCreationGasFollowsBlockExchangeRate() {
        // Given
        final long currentHourStartSeconds = Instant.now().getEpochSecond() / SECONDS_PER_HOUR * SECONDS_PER_HOUR;
        final long historicalHourStartNanos =
                DomainUtils.convertToNanosMax(currentHourStartSeconds - SECONDS_PER_HOUR, 0);
        final long currentHourStartNanos = DomainUtils.convertToNanosMax(currentHourStartSeconds, 0);
        final long blockNumber = 150L;
        final var recordFile = domainBuilder
                .recordFile()
                .customize(file -> file.index(blockNumber)
                        .consensusStart(historicalHourStartNanos)
                        .consensusEnd(historicalHourStartNanos + 1))
                .persist();
        final var historicalRange = Range.closedOpen(recordFile.getConsensusStart(), recordFile.getConsensusEnd());
        final var sender = accountEntityPersistHistoricalCustomizable(
                historicalRange,
                entity -> entity.balance(DEFAULT_ACCOUNT_BALANCE)
                        .createdTimestamp(historicalHourStartNanos)
                        .timestampRange(Range.atLeast(historicalHourStartNanos)));
        accountBalancePersistHistorical(sender.toEntityId(), DEFAULT_ACCOUNT_BALANCE, historicalRange);
        final var senderAddress = getAliasAddressFromEntity(sender);
        final var block = BlockType.of(Long.toString(blockNumber));

        transactionExecutorFactory.get();
        final var exchangeRateManagers = transactionExecutorFactory.getExchangeRateManagers();
        final var originalRates = exchangeRateManagers.stream()
                .map(manager -> ExchangeRateSet.PROTOBUF.toBytes(manager.exchangeRates()))
                .toList();
        try {
            persistExchangeRate(HBAR_EQUIV, HISTORICAL_CENT_EQUIV, historicalHourStartNanos);
            exchangeRateUpdater.refresh(Instant.now());
            final long firstGasEstimationAtBlockRate = hollowCreationGas(senderAddress, block);

            // The test method's call context times SQL out after 4 seconds, and the estimate above uses that up.
            ContractCallContext.run(ctx -> {
                persistExchangeRate(HBAR_EQUIV, LATEST_CENT_EQUIV, currentHourStartNanos);
                exchangeRateUpdater.refresh(Instant.now());
                return null;
            });
            assertThat(exchangeRateManagers.isEmpty()).isFalse();
            for (final var exchangeRateManager : exchangeRateManagers) {
                assertThat(exchangeRateManager
                                .exchangeRates()
                                .currentRateOrThrow()
                                .centEquiv())
                        .isEqualTo(LATEST_CENT_EQUIV);
            }

            // When
            final long secondGasEstimationAtBlockRate = hollowCreationGas(senderAddress, block);

            // Then
            assertThat(secondGasEstimationAtBlockRate)
                    .as("historical hollow-creation gas must use the exchange rate file at the block")
                    .isCloseTo(firstGasEstimationAtBlockRate, offset(1L));
        } finally {
            for (int i = 0; i < exchangeRateManagers.size(); i++) {
                exchangeRateManagers.get(i).systemUpdate(originalRates.get(i));
            }
        }
    }

    /**
     * Testing that sending HBAR to a randomly generated 20-byte EVM address, that is not mapped to an existing
     * accountId will result in hollow account creation.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Native secp256k1 DLL not available on Windows")
    void hollowAccountCreationWorks() {
        // Given
        final var value = 10L;
        final var hollowAccountAlias = domainBuilder.evmAddress();
        final var sender = accountEntityWithEvmAddressPersist();
        final var senderAddress = getAliasAddressFromEntity(sender);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        testWeb3jService.setSender(senderAddress.toHexString());

        // When
        final var functionCall = contract.send_createHollowAccount(
                Bytes.wrap(hollowAccountAlias).toHexString(), BigInteger.valueOf(value));

        // Then
        verifyEthCallAndEstimateGasWithValue(functionCall, contract, senderAddress, value);
    }

    @Test
    void estimateGasForStateChangeCall() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);

        // When
        final var functionCall = contract.send_writeToStorageSlot("test2", BigInteger.ZERO);

        // Then
        verifyEthCallAndEstimateGas(functionCall, contract);
    }

    @ParameterizedTest
    @ValueSource(longs = {774_021L, 1_000_000L})
    void estimateGasForStorageRefundIsSufficientForFreshCall(long gasLimit) {
        // Given: two delegatecalls clear non-zero slots, earning a substantial storage refund.
        transactionExecutorFactory.get();
        final var contract = testWeb3jService.deploy(StorageRefund::deploy);
        final var receiver = Address.fromHexString(contract.getContractAddress());
        final var contractId =
                DomainUtils.fromEvmAddress(receiver.getBytes().toArrayUnsafe()).getId();
        for (int slot = 0; slot < 100; ++slot) {
            final var slotKey =
                    DomainUtils.leftPadBytes(BigInteger.valueOf(slot).toByteArray(), 32);
            domainBuilder
                    .contractState()
                    .customize(s -> s.contractId(contractId).slot(slotKey).value(BigInteger.ONE.toByteArray()))
                    .persist();
        }
        final var data = contract.send_clearAll().encodeFunctionCall();
        final var expectedResult = HEX_PREFIX + "0".repeat(62) + "64";

        // When: estimation runs its own probes; the subsequent call starts with a fresh context.
        final var estimate = contractExecutionParametersBuilder(
                        BlockType.LATEST, data, Address.ZERO, receiver, ETH_ESTIMATE_GAS, 0L)
                .gas(gasLimit)
                .build();
        final var estimatedGas = longValueOf.applyAsLong(
                contractExecutionService.processCall(estimate, _ -> {}).result());
        final var estimatedGasCall = contractExecutionParametersBuilder(
                        BlockType.LATEST, data, Address.ZERO, receiver, ETH_CALL, 0L)
                .gas(estimatedGas)
                .build();

        // Then: even after removing the 5% margin, a fresh call must still execute successfully.
        // This verifies headroom over a sufficient pre-refund limit, including nested-call forwarding costs.
        final var gasWithoutSafetyMargin = estimatedGas * 20 / 21;
        final var unpaddedCall = contractExecutionParametersBuilder(
                        BlockType.LATEST, data, Address.ZERO, receiver, ETH_CALL, 0L)
                .gas(gasWithoutSafetyMargin)
                .build();
        final var unpaddedExecution =
                assertDoesNotThrow(() -> contractExecutionService.processCall(unpaddedCall, _ -> {}));
        assertThat(unpaddedExecution.result()).isEqualTo(expectedResult);
        assertThat(estimatedGas).isGreaterThan(gasWithoutSafetyMargin).isLessThanOrEqualTo(gasLimit);
        final var freshExecution =
                assertDoesNotThrow(() -> contractExecutionService.processCall(estimatedGasCall, _ -> {}));
        assertThat(freshExecution.result()).isEqualTo(expectedResult);
    }

    @Test
    void estimateGasForCreate2ContractDeploy() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);

        // When
        final var functionCall = contract.send_deployViaCreate2();

        // Then
        verifyEthCallAndEstimateGas(functionCall, contract);
    }

    @Test
    void estimateGasForDirectCreateContractDeploy() {
        // Given
        final var sender = accountEntityWithEvmAddressPersist();
        final var senderAddress = getAliasAddressFromEntity(sender);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var serviceParameters = testWeb3jService.serviceParametersForTopLevelContractCreate(
                contract.getContractBinary(), ETH_ESTIMATE_GAS, senderAddress);
        final var actualGas = 1538019L;

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();
        final var estimatedGas = longValueOf.applyAsLong(result);

        // Then
        assertThat(isWithinExpectedGasRange(estimatedGas, actualGas))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGas, actualGas)
                .isTrue();
    }

    @Test
    void estimateGasForDirectCreateContractDeployWithMissingSender() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var serviceParameters = testWeb3jService.serviceParametersForTopLevelContractCreate(
                contract.getContractBinary(), ETH_ESTIMATE_GAS, Address.ZERO);
        final var actualGas = 1538019L;

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();
        final var estimatedGas = longValueOf.applyAsLong(result);

        // Then
        assertThat(isWithinExpectedGasRange(estimatedGas, actualGas))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGas, actualGas)
                .isTrue();
    }

    @Test
    void ethCallForContractDeploy() {
        // Given
        final var contract = testWeb3jService.deployWithoutPersist(EthCall::deploy);
        meterRegistry.clear();
        final var serviceParameters = testWeb3jService.serviceParametersForTopLevelContractCreate(
                contract.getContractBinary(), ETH_CALL, Address.ZERO);

        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertGasLimit(serviceParameters);
        assertThat(result)
                .isEqualTo(Bytes.wrap(testWeb3jService.getContractRuntime()).toHexString());
    }

    @Test
    void nestedContractStateChangesWork() throws Exception {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var stateContract = testWeb3jService.deploy(State::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_nestedCall("testState", stateContract.getContractAddress())
                .send();

        // Then
        assertThat(result).isEqualTo("testState");
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void contractCreationWorks() throws Exception {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();

        // When
        final var result = contract.call_deployContract("state").send();

        // Then
        // "state" is set in the State contract and the State contract updates the state of the parent to the
        // concatenation of the string "state" twice, resulting in this value
        assertThat(result).isEqualTo("statestate");
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
    }

    @Test
    void contractCreationWorksWithIncreasedMaxSignedTxnSize() {
        // Given
        testWeb3jService.setUseContractCallDeploy(true);

        // When
        // The size of the EthCall contract is bigger than 6 KB which is the default max size of init bytecode
        // than can be deployed directly without uploading the contract as a file and then making a separate
        // contract create transaction with a file ID. So, if this deploy works, we have verified that the
        // property for increased maxSignedTxnSize works correctly.
        var result = testWeb3jService.deploy(EthCall::deploy);

        // Then
        assertThat(result.getContractBinary()).isEqualTo(EthCall.BINARY);
    }

    @Test
    void stateChangeWorksWithDynamicEthCall() throws Exception {
        // Given
        final var gasUsedBeforeExecution = getGasUsedBeforeExecution(ETH_CALL);
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        meterRegistry.clear();
        final var newState = "newState";

        // When
        final var result = contract.call_writeToStorageSlot(newState).send();

        // Then
        assertThat(result).isEqualTo(newState);
        assertGasLimit(ETH_CALL, TRANSACTION_GAS_LIMIT);
        assertGasUsedIsPositive(gasUsedBeforeExecution, ETH_CALL);
    }

    @ParameterizedTest
    @MethodSource("provideParametersForErcPrecompileExceptionalHalt")
    void ercPrecompileExceptionalHaltRefundsWholeGasLimit(final CallType callType) {
        // Given
        final var token = fungibleTokenPersist();
        final var contract = testWeb3jService.deploy(ERCTestContract::deploy);
        final var payer = accountEntityWithEvmAddressPersist();
        accountBalancePersist(payer, payer.getCreatedTimestamp());
        testWeb3jService.setSender(toAddress(payer.toEntityId()).toHexString());

        final var functionCall = contract.send_approve(
                toAddress(token.getTokenId()).toHexString(), getAliasFromEntity(payer), BigInteger.valueOf(2));

        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, functionCall.encodeFunctionCall(), Address.ZERO, Address.ZERO, callType, 100L);

        // When
        final long refundableGas = refundableGasAfterExecution(serviceParameters);

        // Then the whole gas limit is refundable, because the execution used all of it.
        assertThat(refundableGas).isEqualTo(TRANSACTION_GAS_LIMIT);
    }

    @ParameterizedTest
    @MethodSource("ercPrecompileCallTypeArgumentsProvider")
    void ercPrecompileContractRevertRefundsUnusedGas(final CallType callType, final long gasLimit) {
        // Given
        final var payer = accountEntityWithEvmAddressPersist();
        accountBalancePersist(payer, payer.getBalance());
        testWeb3jService.setSender(toAddress(payer.toEntityId()).toHexString());

        final var contract = testWeb3jService.deploy(ERCTestContract::deploy);
        final var functionCall = contract.call_nameNonStatic(Address.ZERO.toHexString());

        final var serviceParameters = contractExecutionParametersBuilder(
                        BlockType.LATEST,
                        functionCall.encodeFunctionCall(),
                        Address.ZERO,
                        Address.fromHexString(contract.getContractAddress()),
                        callType,
                        0L)
                .gas(gasLimit)
                .build();
        final var expectedGasUsed = gasUsedAfterExecution(serviceParameters);

        // When
        final long refundableGas = refundableGasAfterExecution(serviceParameters);

        // Then
        assertThat(refundableGas).isEqualTo(gasLimit - expectedGasUsed);
    }

    @ParameterizedTest
    @MethodSource("ercPrecompileCallTypeArgumentsProvider")
    void ercPrecompileSuccessRefundsUnusedGas(final CallType callType, final long gasLimit) {
        // Given
        final var token = fungibleTokenPersist();
        final var contract = testWeb3jService.deploy(ERCTestContract::deploy);
        final var functionCall =
                contract.call_name(toAddress(token.getTokenId()).toHexString());

        final var serviceParameters = contractExecutionParametersBuilder(
                        BlockType.LATEST,
                        functionCall.encodeFunctionCall(),
                        Address.ZERO,
                        Address.fromHexString(contract.getContractAddress()),
                        callType,
                        0L)
                .gas(gasLimit)
                .build();
        final var expectedGasUsed = gasUsedAfterExecution(serviceParameters);

        // When
        final long refundableGas = refundableGasAfterExecution(serviceParameters);

        // Then
        assertThat(refundableGas).isEqualTo(gasLimit - expectedGasUsed);
    }

    @ParameterizedTest
    @CsvSource({
        "0000000000000000000000000000000000000167",
        "0000000000000000000000000000000000000168",
        "0000000000000000000000000000000000000169"
    })
    void callSystemPrecompileWithEmptyData(final String addressHex) {
        // Given
        final var address = Address.fromHexString(addressHex);
        final var serviceParameters = getContractExecutionParameters(HEX_PREFIX, address);

        // Then
        assertThatThrownBy(() -> contractExecutionService
                        .processCall(serviceParameters, _ -> {})
                        .result())
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessage(CONTRACT_EXECUTION_EXCEPTION.name());
    }

    @Test
    void erc20TransferWithHollowAccountSender() {
        // Given
        final var fungibleToken = fungibleTokenCustomizable(t -> t.kycKey(ECDSA_KEY));
        final var senderAccount = hollowAccountPersist();
        final var receiverAccount = hollowAccountPersist();
        final var tokenAddress = toAddress(fungibleToken.getTokenId());

        final var tokenAmount = 4096;
        final var tokenAmountHex = Integer.toHexString(tokenAmount);
        final var ercTransferFuncSignature = "0xa9059cbb";
        final var receiverAlias = getAliasFromEntity(receiverAccount).substring(HEX_PREFIX.length());
        final var hexData = String.format(
                "%s000000000000000000000000%s000000000000000000000000000000000000000000000000000000000000%s",
                ercTransferFuncSignature, receiverAlias, tokenAmountHex);

        tokenAccount(ta -> ta.accountId(senderAccount.getId())
                .tokenId(fungibleToken.getTokenId())
                .balance(tokenAmount));

        final var serviceParameters = getContractExecutionParametersWithValue(
                BlockType.LATEST, hexData, toAddress(senderAccount.getId()), tokenAddress, ETH_CALL, 0L);
        // When
        final var result =
                contractExecutionService.processCall(serviceParameters, _ -> {}).result();

        // Then
        assertThat(result).isEqualTo("0x0000000000000000000000000000000000000000000000000000000000000001");
    }

    @ParameterizedTest
    @CsvSource({
        // The refund percent is 50, so at most 500,000 of the 1,000,000 gas limit is refundable.
        "100000, true, 500000",
        "800000, true, 200000",
        "800000, false, 200000",
        "1000000, false, 500000"
    })
    void refundableGasIsCappedAtRefundPercent(
            final long gasUsed, final boolean successful, final long expectedRefundableGas) {
        // Given
        final var throttleProperties = new ThrottleProperties();
        throttleProperties.setGasLimitRefundPercent(50);
        final var functionResult =
                ContractFunctionResult.newBuilder().gasUsed(gasUsed).build();
        final var mockedTransactionExecutionService = mock(TransactionExecutionService.class);
        given(mockedTransactionExecutionService.execute(any(), anyLong()))
                .willReturn(new EvmTransactionResult(successful ? SUCCESS : FAIL_INVALID, functionResult));
        final var service = new ContractExecutionService(
                meterRegistry,
                binaryGasEstimator,
                recordFileService,
                evmProperties,
                throttleProperties,
                mockedTransactionExecutionService);
        final var params = contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, Address.ZERO, Address.ZERO, ETH_CALL, 0L)
                .gas(1_000_000L)
                .build();

        // When
        try {
            service.doProcessCall(params, params.getGas(), false);
        } catch (MirrorEvmTransactionException e) {
            // Failed executions still record their refundable gas.
        }

        // Then
        assertThat(ContractCallContext.get().getRefundableGas()).isEqualTo(expectedRefundableGas);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @ExtendWith(OutputCaptureExtension.class)
    void runtimeErrorsDoNotLeakDetails(
            final boolean estimate, final boolean illegalState, final CapturedOutput output) {
        // Given
        final var failure = illegalState
                ? new IllegalStateException(INTERNAL_DETAIL)
                : new IllegalArgumentException(INTERNAL_DETAIL);
        final var mockedTransactionExecutionService = mock(TransactionExecutionService.class);
        given(mockedTransactionExecutionService.execute(any(), anyLong())).willThrow(failure);
        final var service = new ContractExecutionService(
                meterRegistry,
                binaryGasEstimator,
                recordFileService,
                evmProperties,
                new ThrottleProperties(),
                mockedTransactionExecutionService);
        final var params = getContractExecutionParameters(HEX_PREFIX, Address.ZERO);

        // When / Then
        assertThatThrownBy(() -> service.doProcessCall(params, params.getGas(), estimate))
                .isInstanceOfSatisfying(MirrorEvmTransactionException.class, exception -> {
                    assertThat(exception.getResponseCode()).isEqualTo(FAIL_INVALID);
                    assertThat(exception.getDetail()).isEmpty();
                    assertThat(exception.getData()).isEmpty();
                });
        assertThat(output.getAll().contains(INTERNAL_DETAIL)).isEqualTo(!estimate);
        // With no result, the whole gas limit is refundable, but gas estimation iterations do not record it.
        assertThat(ContractCallContext.get().getRefundableGas()).isEqualTo(estimate ? 0L : params.getGas());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void processCallRestoresRefundableGas(final boolean successful) {
        // Given
        final var throttleProperties = new ThrottleProperties();
        throttleProperties.setGasLimitRefundPercent(50);
        final var functionResult =
                ContractFunctionResult.newBuilder().gasUsed(800_000L).build();
        final var mockedTransactionExecutionService = mock(TransactionExecutionService.class);
        given(mockedTransactionExecutionService.execute(any(), anyLong()))
                .willReturn(new EvmTransactionResult(successful ? SUCCESS : FAIL_INVALID, functionResult));
        final var service = new ContractExecutionService(
                meterRegistry,
                binaryGasEstimator,
                recordFileService,
                evmProperties,
                throttleProperties,
                mockedTransactionExecutionService);
        final var params = contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, Address.ZERO, Address.ZERO, ETH_CALL, 0L)
                .gas(1_000_000L)
                .build();
        final var restoreGas = mock(LongConsumer.class);

        // When
        try {
            service.processCall(params, restoreGas);
        } catch (MirrorEvmTransactionException e) {
            // Failed executions still restore their refundable gas.
        }

        // Then
        verify(restoreGas).accept(200_000L);
        verifyNoMoreInteractions(restoreGas);
    }

    @Test
    void processCallRestoresAllGasWhenFailingBeforeExecution() {
        // Given
        final var service = new ContractExecutionService(
                meterRegistry,
                binaryGasEstimator,
                recordFileService,
                evmProperties,
                new ThrottleProperties(),
                mock(TransactionExecutionService.class));
        // An address that is not hex fails while the state overrides are read, before the EVM runs.
        final var stateOverride = new StateOverride();
        stateOverride.setAddress("0xzz");
        final var params = contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, Address.ZERO, Address.ZERO, ETH_CALL, 0L)
                .stateOverrides(List.of(stateOverride))
                .build();
        final var restoreGas = mock(LongConsumer.class);

        // When / Then
        assertThatThrownBy(() -> service.processCall(params, restoreGas)).isInstanceOf(NumberFormatException.class);
        verify(restoreGas).accept(params.getGas());
        verifyNoMoreInteractions(restoreGas);
    }

    private double getGasUsedBeforeExecution(final CallType callType) {
        final var callCounter = meterRegistry.find(GAS_USED_METRIC).counters().stream()
                .filter(c -> callType.name().equals(c.getId().getTag("type")))
                .findFirst();

        var gasUsedBeforeExecution = 0d;
        if (callCounter.isPresent()) {
            gasUsedBeforeExecution = callCounter.get().count();
        }

        return gasUsedBeforeExecution;
    }

    private void assertGasUsedIsPositive(final double gasUsedBeforeExecution, final CallType callType) {
        final var counter = meterRegistry.find(GAS_USED_METRIC).counters().stream()
                .filter(c -> callType.name().equals(c.getId().getTag(TAG_TYPE)))
                .findFirst()
                .get();

        final var counterInvocation = meterRegistry.find(EVM_INVOCATION_METRIC).counters().stream()
                .filter(c -> callType.name().equals(c.getId().getTag(TAG_TYPE)))
                .findFirst()
                .get();

        final var gasConsumed = counter.count() - gasUsedBeforeExecution;
        assertThat(gasConsumed).isPositive();
        assertThat(counterInvocation.count()).isEqualTo(1L);
        assertThat(counterInvocation.getId().getTag(TAG_BLOCK)).isEqualTo(BlockType.LATEST.toString());
    }

    private void assertGasLimit(ContractExecutionParameters parameters) {
        assertGasLimit(parameters.getCallType(), parameters.getGas());
    }

    private void assertGasLimit(final CallType callType, final long gasLimit) {
        final var counter = meterRegistry.find(GAS_LIMIT_METRIC).counters().stream()
                .filter(c -> callType.name().equals(c.getId().getTag(TAG_TYPE)))
                .findFirst()
                .get();

        assertThat(counter.count()).isEqualTo(gasLimit);
    }

    private Entity systemAccountEntityWithEvmAddressPersist() {
        final var systemAccountEntityId = EntityId.of(commonProperties.getShard(), commonProperties.getRealm(), 700);

        return domainBuilder
                .entity()
                .customize(e -> e.id(systemAccountEntityId.getId())
                        .num(systemAccountEntityId.getNum())
                        .alias(toEvmAddress(systemAccountEntityId))
                        .balance(20000L))
                .persist();
    }

    private ContractExecutionParameters getContractExecutionParameters(
            final String dataHex, final Address receiverAddress) {
        return contractExecutionParametersBuilder(
                        BlockType.LATEST, dataHex, Address.ZERO, receiverAddress, CallType.ETH_CALL, 0L)
                .build();
    }

    private ContractExecutionParameters getContractExecutionParametersWithValue(
            final BlockType blockType,
            final String dataHex,
            final Address senderAddress,
            final Address receiverAddress,
            final CallType callType,
            final long value) {
        return contractExecutionParametersBuilder(blockType, dataHex, senderAddress, receiverAddress, callType, value)
                .build();
    }

    private ContractExecutionParameters getContractExecutionParametersWithGasAndValue(
            final Address senderAddress, final Address receiverAddress, final long gasPrice, final long value) {
        return contractExecutionParametersBuilder(
                        BlockType.LATEST, HEX_PREFIX, senderAddress, receiverAddress, ETH_CALL, value)
                .gasPrice(gasPrice)
                .build();
    }

    private ContractExecutionParameters.ContractExecutionParametersBuilder contractExecutionParametersBuilder(
            final BlockType blockType,
            final String dataHex,
            final Address senderAddress,
            final Address receiverAddress,
            final CallType callType,
            final long value) {
        return ContractExecutionParameters.builder()
                .block(blockType)
                .callData(hexToBytes(dataHex))
                .callType(callType)
                .gas(TRANSACTION_GAS_LIMIT)
                .gasPrice(0L)
                .isEstimate(ETH_ESTIMATE_GAS == callType)
                .isStatic(false)
                .receiver(receiverAddress)
                .sender(senderAddress)
                .value(value);
    }

    private long hollowCreationGas(final Address sender, final BlockType block) {
        final var hollowAlias = Address.wrap(Bytes.wrap(domainBuilder.evmAddress()));
        return contractExecutionService
                .processCall(
                        getContractExecutionParametersWithValue(block, HEX_PREFIX, sender, hollowAlias, ETH_CALL, 1L),
                        _ -> {})
                .gasUsed();
    }

    private long refundableGasAfterExecution(final ContractExecutionParameters serviceParameters) {
        final var refundableGas = new AtomicLong();
        try {
            contractExecutionService.processCall(serviceParameters, refundableGas::set);
        } catch (MirrorEvmTransactionException e) {
            // Failed executions still restore their refundable gas.
        }
        return refundableGas.get();
    }

    private Address persistAliasedAccountAddress() {
        final var keyPair = ECKeyPair.create(BigInteger.TWO);
        final var alias = Numeric.hexStringToByteArray(Keys.getAddress(keyPair.getPublicKey()));
        final var aliasedAccount = accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT)
                .key(getProtobufKeyECDSA(keyPair.getPublicKey()))
                .alias(alias)
                .evmAddress(alias)
                .delegationAddress(null));
        return getAliasAddressFromEntity(aliasedAccount);
    }

    @SuppressWarnings("unchecked")
    private <T extends Type> T decodeFirst(final String hexResult, final Class<T> type) {
        return (T) FunctionReturnDecoder.decode(hexResult, List.of(TypeReference.create((Class<Type>) type)))
                .get(0);
    }

    @Nested
    class EVM46Validation {

        private static final Address NON_EXISTING_ADDRESS =
                Address.fromHexString("0xa7d9ddbe1f17865597fbd27ec712455208b6b76d");

        @Test
        void callToNonExistingContract() {
            // Given
            final var serviceParameters = getContractExecutionParameters(HEX_PREFIX, NON_EXISTING_ADDRESS);

            // When
            final var result = contractExecutionService
                    .processCall(serviceParameters, _ -> {})
                    .result();

            // Then
            assertThat(result).isEqualTo(HEX_PREFIX);
            assertGasLimit(serviceParameters);
        }

        @Test
        void transferToNonExistingContract() {
            // Given
            final var payer = accountEntityWithEvmAddressPersist();

            // The NON_EXISTING_ADDRESS should be a valid EVM alias key(Ethereum-style address derived from an ECDSA
            // public key), otherwise INVALID_ALIAS_KEY could be thrown
            final var serviceParameters = getContractExecutionParametersWithValue(
                    BlockType.LATEST, HEX_PREFIX, getAliasAddressFromEntity(payer), NON_EXISTING_ADDRESS, ETH_CALL, 1L);

            // When
            final var result = contractExecutionService
                    .processCall(serviceParameters, _ -> {})
                    .result();

            // Then
            assertThat(result).isEqualTo(HEX_PREFIX);
            assertGasLimit(serviceParameters);
        }

        @Test
        void transferToNonExistingAddressEstimateGas() {
            // Given
            final var payer = accountEntityWithEvmAddressPersist();

            // The NON_EXISTING_ADDRESS should be a valid EVM alias key(Ethereum-style address derived from an ECDSA
            // public key), otherwise INVALID_ALIAS_KEY could be thrown
            final var serviceParameters = getContractExecutionParametersWithValue(
                    BlockType.LATEST,
                    HEX_PREFIX,
                    getAliasAddressFromEntity(payer),
                    NON_EXISTING_ADDRESS,
                    ETH_ESTIMATE_GAS,
                    10000000L);

            // When
            final var result = contractExecutionService
                    .processCall(serviceParameters, _ -> {})
                    .result();

            // Then
            final long expectedGas = 607854L;
            final long estimatedGas = Long.parseLong(result.substring(2), 16);
            assertThat(isWithinExpectedGasRange(estimatedGas, expectedGas))
                    .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimatedGas, expectedGas)
                    .isTrue();
        }
    }

    @Nested
    class DynamicBalanceValidationTests {

        @Test
        void balanceValidationEnabledWhenValueIsNonZero() {
            // Given
            final var receiver = accountEntityWithEvmAddressPersist();
            final var sender = accountEntityPersistCustomizable(e -> e.balance(100L));
            final var params = getContractExecutionParametersWithGasAndValue(
                    getAliasAddressFromEntity(sender), getAliasAddressFromEntity(receiver), 0L, 1000L);

            // Then
            assertThatThrownBy(() -> contractExecutionService
                            .processCall(params, _ -> {})
                            .result())
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INSUFFICIENT_PAYER_BALANCE.name());
        }

        @Test
        void balanceValidationEnabledWhenGasPriceIsNonZero() {
            // Given
            final var receiver = accountEntityWithEvmAddressPersist();
            final var sender = accountEntityPersistCustomizable(e -> e.balance(100L));
            final var params = getContractExecutionParametersWithGasAndValue(
                    getAliasAddressFromEntity(sender), getAliasAddressFromEntity(receiver), 1_000_000L, 0L);

            // Then
            assertThatThrownBy(() -> contractExecutionService
                            .processCall(params, _ -> {})
                            .result())
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessage(INSUFFICIENT_PAYER_BALANCE.name());
        }

        @Test
        void balanceValidationDisabledWhenFromNotProvided() {
            // Given
            final var receiver = accountEntityWithEvmAddressPersist();
            final var params = getContractExecutionParametersWithGasAndValue(
                    Address.ZERO, getAliasAddressFromEntity(receiver), 0L, 0L);

            // Then
            assertDoesNotThrow(
                    () -> contractExecutionService.processCall(params, _ -> {}).result());
        }

        @Test
        void balanceValidationDisabledWhenAllFieldsAreZero() {
            // Given
            final var receiver = accountEntityWithEvmAddressPersist();
            final var sender = accountEntityPersistCustomizable(e -> e.balance(100L));
            final var params = getContractExecutionParametersWithGasAndValue(
                    getAliasAddressFromEntity(sender), getAliasAddressFromEntity(receiver), 0L, 0L);

            // Then
            assertDoesNotThrow(
                    () -> contractExecutionService.processCall(params, _ -> {}).result());
        }
    }

    private static final String STORAGE_SLOT_0_KEY =
            "0x0000000000000000000000000000000000000000000000000000000000000000";

    @Nested
    class StateOverrides {

        @Test
        void processCallAppliesStateOverridesToContractStorage() {
            // Given
            final var contract = testWeb3jService.deploy(StorageContract::deploy);
            meterRegistry.clear();
            final var functionCall = contract.call_slot0();

            final var storageEntry = new StorageEntry();
            final var slotValue = "11".repeat(32);
            storageEntry.setKey(STORAGE_SLOT_0_KEY);
            storageEntry.setValue(HEX_PREFIX + slotValue);

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(contract.getContractAddress().toLowerCase());
            stateOverride.setState(List.of(storageEntry));

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(new BigInteger(slotValue, 16));
            assertThat(result.gasUsed()).isPositive();
        }

        @Test
        void processCallAppliesStateDiffOverridesToContractStorage() {
            // Given
            final var contract = testWeb3jService.deploy(StorageContract::deploy);
            meterRegistry.clear();
            final var functionCall = contract.call_slot0();

            final var storageEntry = new StorageEntry();
            final var slotValue = "22".repeat(32);
            storageEntry.setKey(STORAGE_SLOT_0_KEY);
            storageEntry.setValue(HEX_PREFIX + slotValue);

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(contract.getContractAddress().toLowerCase());
            stateOverride.setStateDiff(List.of(storageEntry));

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(new BigInteger(slotValue, 16));
            assertThat(result.gasUsed()).isPositive();
        }

        @Test
        void processCallAppliesBytecodeOverride() {
            // Given: StorageContract is deployed, but its bytecode is overridden with EthCall runtime
            final var ethCall = testWeb3jService.deploy(EthCall::deploy);
            final var overrideBytecode = BytecodeUtils.extractRuntimeBytecode(EthCall.BINARY);
            final var contract = testWeb3jService.deploy(StorageContract::deploy);
            meterRegistry.clear();
            final var functionCall = ethCall.call_multiplySimpleNumbers();

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(contract.getContractAddress().toLowerCase());
            stateOverride.setCode(overrideBytecode);

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then: EthCall logic runs at the StorageContract address
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(BigInteger.valueOf(4L));
            assertThat(result.gasUsed()).isPositive();
        }

        @ParameterizedTest(name = "aliasedAccount={0}")
        @ValueSource(booleans = {false, true})
        void processCallAppliesBytecodeAndStorageOverrides(final boolean aliasedAccount) {
            // Given: The target is either a non-persisted contract address or an existing EOA addressed by its ECDSA
            // alias; in both cases the overrides provide contract bytecode and storage
            final var contract = testWeb3jService.deployWithoutPersist(StorageContract::deploy);
            meterRegistry.clear();
            final var functionCall = contract.call_slot0();
            final var targetAddress = aliasedAccount
                    ? persistAliasedAccountAddress()
                    : Address.fromHexString(contract.getContractAddress());

            final var storageEntry = new StorageEntry();
            final var slotValue = "33".repeat(32);
            storageEntry.setKey(STORAGE_SLOT_0_KEY);
            storageEntry.setValue(HEX_PREFIX + slotValue);

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(targetAddress.toHexString());
            stateOverride.setCode(BytecodeUtils.extractRuntimeBytecode(StorageContract.BINARY));
            if (aliasedAccount) {
                stateOverride.setStateDiff(List.of(storageEntry));
                stateOverride.setBalance(200L);
            } else {
                stateOverride.setState(List.of(storageEntry));
            }

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            targetAddress,
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then: Alias resolution must not bypass the code and storage overrides
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(new BigInteger(slotValue, 16));
            assertThat(result.gasUsed()).isPositive();
        }

        @ParameterizedTest(name = "aliasedAccount={0}")
        @ValueSource(booleans = {false, true})
        void processCallAppliesBytecodeAndStorageOverridesToNonExistingAddress(final boolean aliasedAccount) {
            // Given: The target address does not correspond to any entity in the database; the overrides provide
            // both the contract bytecode and its storage
            final var targetAddress =
                    aliasedAccount ? Address.fromHexString("0x" + "ab".repeat(20)) : toAddress(9_999_999L);
            // The contract is not persisted; it is only used to encode the slot0() call
            final var functionCall = testWeb3jService
                    .deployWithoutPersist(StorageContract::deploy)
                    .call_slot0();
            meterRegistry.clear();

            final var storageEntry = new StorageEntry();
            final var slotValue = "44".repeat(32);
            storageEntry.setKey(STORAGE_SLOT_0_KEY);
            storageEntry.setValue(HEX_PREFIX + slotValue);

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(targetAddress.toHexString());
            stateOverride.setCode(BytecodeUtils.extractRuntimeBytecode(StorageContract.BINARY));
            stateOverride.setState(List.of(storageEntry));

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            targetAddress,
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then: The overridden code runs at the non-existing address and reads the overridden storage
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(new BigInteger(slotValue, 16));
            assertThat(result.gasUsed()).isPositive();
        }

        @Test
        void processCallAppliesBytecodeOverrideNegative() {
            // Given: StorageContract is deployed, but its bytecode is overridden with random bytecode
            final var overrideBytecode = "0x123456";
            final var contract = testWeb3jService.deploy(StorageContract::deploy);
            final var functionCall = contract.call_slot0();

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(contract.getContractAddress().toLowerCase());
            stateOverride.setCode(overrideBytecode);

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // Then: The random bytecode gets executed, which results in CONTRACT_EXECUTION_EXCEPTION
            assertThatThrownBy(() -> contractExecutionService.processCall(params, _ -> {}))
                    .isInstanceOf(MirrorEvmTransactionException.class)
                    .hasMessageContaining(ResponseCodeEnum.CONTRACT_EXECUTION_EXCEPTION.name());
        }

        @Test
        void processCallAppliesAccountBalanceOverride() {
            // Given
            final var account = accountEntityPersist();
            final var accountAddress = Address.fromHexString(CommonUtils.hex(toEvmAddress(account.toEntityId())));
            final var contract = testWeb3jService.deploy(EthCall::deploy);
            meterRegistry.clear();
            final var functionCall = contract.call_getAccountBalance(accountAddress.toHexString());

            final long overrideBalance = 100L;
            final var stateOverride = new StateOverride();
            stateOverride.setAddress(accountAddress.toHexString());
            stateOverride.setBalance(overrideBalance);

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then
            assertThat(decodeFirst(result.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(overrideBalance));
            assertThat(decodeFirst(result.result(), Uint256.class).getValue())
                    .isNotEqualTo(BigInteger.valueOf(DEFAULT_SMALL_ACCOUNT_BALANCE));
            assertThat(result.gasUsed()).isPositive();
        }

        @Test
        void applyBalanceStateOverridesOverridesToNumericAndAliasedAccounts() {
            // Given
            final var initialBalance = 83_333_334L;
            final var numericAccount = accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT)
                    .alias(null)
                    .evmAddress(null)
                    .delegationAddress(null)
                    .balance(initialBalance));
            final var keyPair = ECKeyPair.create(BigInteger.ONE);
            final var publicKey = getProtobufKeyECDSA(keyPair.getPublicKey());
            final var alias = Numeric.hexStringToByteArray(Keys.getAddress(keyPair.getPublicKey()));
            final var aliasedAccount = accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT)
                    .key(publicKey)
                    .alias(alias)
                    .evmAddress(alias)
                    .delegationAddress(null)
                    .balance(initialBalance));
            final var numericAddress = toAddress(numericAccount.getNum());
            final var aliasAddress = getAliasAddressFromEntity(aliasedAccount);
            final var contract = testWeb3jService.deploy(EthCall::deploy);
            final var contractAddress = Address.fromHexString(contract.getContractAddress());
            final var numericParams = contractExecutionParametersBuilder(
                    BlockType.LATEST,
                    contract.call_getAccountBalance(numericAddress.toHexString())
                            .encodeFunctionCall(),
                    Address.ZERO,
                    contractAddress,
                    ETH_CALL,
                    0L);
            final var aliasParams = contractExecutionParametersBuilder(
                    BlockType.LATEST,
                    contract.call_getAccountBalance(aliasAddress.toHexString()).encodeFunctionCall(),
                    Address.ZERO,
                    contractAddress,
                    ETH_CALL,
                    0L);
            final var numericBalance = contractExecutionService.processCall(numericParams.build(), _ -> {});
            final var aliasBalance = contractExecutionService.processCall(aliasParams.build(), _ -> {});
            assertThat(decodeFirst(numericBalance.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(initialBalance));
            assertThat(decodeFirst(aliasBalance.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(initialBalance));

            final var numericOverride = new StateOverride();
            numericOverride.setAddress(numericAddress.toHexString());
            numericOverride.setBalance(100L);
            final var aliasOverride = new StateOverride();
            aliasOverride.setAddress(aliasAddress.toHexString());
            aliasOverride.setBalance(200L);
            final var overrides = List.of(numericOverride, aliasOverride);

            // When
            final var numericResult = contractExecutionService.processCall(
                    numericParams.stateOverrides(overrides).build(), _ -> {});
            final var aliasResult = contractExecutionService.processCall(
                    aliasParams.stateOverrides(overrides).build(), _ -> {});

            // Then: Alias resolution must not bypass the account balance override.
            assertThat(decodeFirst(numericResult.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(100L));
            assertThat(decodeFirst(aliasResult.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(200L));

            // Overrides must not change the balances returned by subsequent ordinary requests.
            final var numericBalanceAfter = contractExecutionService.processCall(
                    numericParams.stateOverrides(List.of()).build(), _ -> {});
            final var aliasBalanceAfter = contractExecutionService.processCall(
                    aliasParams.stateOverrides(List.of()).build(), _ -> {});
            assertThat(decodeFirst(numericBalanceAfter.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(initialBalance));
            assertThat(decodeFirst(aliasBalanceAfter.result(), Uint256.class).getValue())
                    .isEqualTo(BigInteger.valueOf(initialBalance));
        }

        @Test
        void processCallAppliesAccountOverrideForMissingAccount() {
            // Given
            final var contract = testWeb3jService.deploy(EthCall::deploy);
            meterRegistry.clear();
            final var missingAccountAddress = toAddress(9000L);
            final var functionCall = contract.call_getAccountBalance(missingAccountAddress.toHexString());

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(missingAccountAddress.toHexString());
            stateOverride.setBalance(100L);
            stateOverride.setNonce(42L);

            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            functionCall.encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then
            assertThat(decodeFirst(result.result(), Uint256.class).getValue()).isEqualTo(BigInteger.valueOf(100L));
            assertThat(result.gasUsed()).isPositive();
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void processCallAppliesAccountNonceOverride(final boolean unhex) {
            // Given
            final var account = accountEntityPersistCustomizable(
                    e -> e.ethereumNonce(1L).evmAddress(null).alias(null));
            final var accountId = EntityIdUtils.toAccountId(account.toEntityId());
            final var accountAddress = Address.fromHexString(CommonUtils.hex(toEvmAddress(account.toEntityId())));
            final var contract = testWeb3jService.deploy(EthCall::deploy);
            meterRegistry.clear();

            final var capturedNonce = new AtomicReference<Long>();
            doAnswer(invocation -> {
                        final Account loaded = (Account) invocation.callRealMethod();
                        if (accountId.equals(invocation.getArgument(0))) {
                            capturedNonce.set(loaded.ethereumNonce());
                        }
                        return loaded;
                    })
                    .when(accountReadableKVState)
                    .get(eq(accountId));

            final var stateOverride = new StateOverride();
            stateOverride.setAddress(
                    unhex ? accountAddress.getBytes().toUnprefixedHexString() : accountAddress.toHexString());
            stateOverride.setNonce(42L);
            final var params = contractExecutionParametersBuilder(
                            BlockType.LATEST,
                            contract.call_getAccountBalance(accountAddress.toHexString())
                                    .encodeFunctionCall(),
                            Address.ZERO,
                            Address.fromHexString(contract.getContractAddress()),
                            ETH_CALL,
                            0L)
                    .stateOverrides(List.of(stateOverride))
                    .build();

            // When
            final var result = contractExecutionService.processCall(params, _ -> {});

            // Then
            assertThat(capturedNonce.get()).isEqualTo(42L);
            assertThat(capturedNonce.get()).isNotEqualTo(account.getEthereumNonce());
            assertThat(result.gasUsed()).isPositive();
        }
    }
}

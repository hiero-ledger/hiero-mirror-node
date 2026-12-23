// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_EXECUTION_EXCEPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.REVERT_REASON;
import static com.hedera.services.stream.proto.ContractActionType.SYSTEM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.equalToIgnoringCase;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.TRANSACTION_GAS_LIMIT;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.stateOverride;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.config.data.BlockStreamConfig;
import io.micrometer.core.instrument.Counter;
import jakarta.annotation.Resource;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.ToLongBiFunction;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionResponse.TypeEnum;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.convert.BytesDecoder;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
import org.hiero.mirror.web3.repository.ContractActionRepository;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.utils.BytecodeUtils;
import org.hiero.mirror.web3.viewmodel.ActionTraceBundle;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.web3j.generated.EthCall;
import org.hiero.mirror.web3.web3j.generated.EvmCodes;
import org.hiero.mirror.web3.web3j.generated.InternalCaller;
import org.hiero.mirror.web3.web3j.generated.TestContract;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.protocol.core.RemoteFunctionCall;

@AutoConfigureMockMvc
class ContractDebugServiceTest extends AbstractContractCallServiceOpcodeTracerTest {

    private static final String ACTIONS_URI = "/api/v1/contracts/call/actions";
    private static final long CODE_DEPOSIT_GAS_PER_BYTE = 200L;
    private static final int NUM_DEPTHS = 4;
    private static final int ACTIONS_PER_DEPTH = 2;

    /** A database query of the transaction passes the deadline. */
    private static final Execution QUERY_TIMEOUT = (_, _) -> {
        throw new QueryTimeoutException("Transaction timed out");
    };

    @MockitoBean
    private ContractActionRepository contractActionRepository;

    @Qualifier(CACHE_MANAGER_RECORD_FILE_LATEST)
    @Resource
    private CacheManager recordFileLatestCacheManager;

    @Resource
    private MockMvc mockMvc;

    @Resource
    private Web3Properties web3Properties;

    private boolean actionsEnabled;
    private boolean blockOverridesEnabled;
    private NavigableMap<Long, Duration> blockPeriods;
    private boolean sharedWritableState;
    private boolean traceMultipleTransactions;

    @BeforeEach
    void setUp() {
        actionsEnabled = actionsApi().isEnabled();
        blockPeriods = evmProperties.getBlockPeriods();
        blockOverridesEnabled = web3Properties.isEnableBlockOverrides();
        sharedWritableState = evmProperties.isSharedWritableState();
        traceMultipleTransactions = evmProperties.isTraceMultipleTransactions();
    }

    @AfterEach
    void tearDown() {
        actionsApi().setEnabled(actionsEnabled);
        web3Properties.setEnableBlockOverrides(blockOverridesEnabled);
        evmProperties.setBlockPeriods(blockPeriods);
        evmProperties.setSharedWritableState(sharedWritableState);
        evmProperties.setTraceMultipleTransactions(traceMultipleTransactions);
    }

    @Test
    void actionsEndpointTracesEveryBundle() throws Exception {
        final var evmCodes = testWeb3jService.deploy(EvmCodes::deploy);
        final var ethCall = testWeb3jService.deploy(EthCall::deploy);
        publishFixtureBlock();
        final var body = """
                {"bundles": [{"block_override": {"block_number": 80},
                              "transactions": [{"data": "%1$s", "to": "%2$s"}]},
                             {"transactions": [{"data": "%1$s", "to": "%2$s"}, {"data": "%3$s", "to": "%4$s"}]}]}
                """.formatted(
                        evmCodes.call_getBlockNumber().encodeFunctionCall(),
                        evmCodes.getContractAddress(),
                        ethCall.send_testRevert().encodeFunctionCall(),
                        ethCall.getContractAddress());

        actionsCall(body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundles", hasSize(3)))
                .andExpect(jsonPath("$.bundles[0].to", equalToIgnoringCase(evmCodes.getContractAddress())))
                .andExpect(jsonPath("$.bundles[0].output").value(uint256Hex(80L)))
                // The bundle without an override runs in the block after the previous bundle's.
                .andExpect(jsonPath("$.bundles[1].output").value(uint256Hex(81L)))
                .andExpect(jsonPath("$.bundles[2].error").value("execution reverted"))
                .andExpect(jsonPath("$.bundles[2].revert_reason").value("Custom revert message"));
    }

    @Test
    void actionsEndpointReturnsTheActionsSoFarWhenTheTraceTimesOut() throws Exception {
        stubExecutions(List.of(records(action("0x01", TypeEnum.CALL)), QUERY_TIMEOUT));
        final var body = """
                {"bundles": [{"transactions": [{"to": "%1$s"}]}, {"transactions": [{"to": "%1$s"}]}]}
                """.formatted(Address.ZERO.toHexString());

        actionsCall(body)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.bundles", hasSize(1)))
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"));
    }

    @Test
    void actionsEndpointReportsASenderThatDoesNotExistOnItsTransaction() throws Exception {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var recordFile = publishFixtureBlock();
        final var unknownSender = toAddress(9_999_999L).toHexString();
        final var body = """
                {"bundles": [{"transactions": [{"data": "%1$s", "from": "%2$s", "to": "%3$s"},
                                               {"data": "%1$s", "to": "%3$s"}]}]}
                """.formatted(
                contract.call_getBlockNumber().encodeFunctionCall(), unknownSender, contract.getContractAddress());

        // The transaction never reaches the EVM, so its action holds the request values, and the next one still runs.
        actionsCall(body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundles", hasSize(2)))
                .andExpect(jsonPath("$.bundles[0].error").value(PAYER_ACCOUNT_NOT_FOUND.name()))
                .andExpect(jsonPath("$.bundles[0].from").value(unknownSender))
                .andExpect(jsonPath("$.bundles[0].to", equalToIgnoringCase(contract.getContractAddress())))
                .andExpect(jsonPath("$.bundles[0].type").value(TypeEnum.CALL.getValue()))
                .andExpect(jsonPath("$.bundles[0].gas_used").value(0))
                .andExpect(jsonPath("$.bundles[0].calls", hasSize(0)))
                .andExpect(jsonPath("$.bundles[1].error").value(nullValue()))
                .andExpect(jsonPath("$.bundles[1].output").value(uint256Hex(recordFile.getIndex())));
    }

    @Test
    void actionsEndpointRejectsValueWithoutSender() throws Exception {
        final var receiver = accountEntityWithEvmAddressPersist();
        publishFixtureBlock();
        final var body = """
                {"bundles": [{"transactions": [{"to": "%s", "value": 100}]}]}
                """.formatted(getAliasFromEntity(receiver));

        // The default payer does not send value, so the zero address is the sender, the same as on eth_call.
        actionsCall(body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundles", hasSize(1)))
                .andExpect(jsonPath("$.bundles[0].error").value(PAYER_ACCOUNT_NOT_FOUND.name()))
                .andExpect(jsonPath("$.bundles[0].from").value(Address.ZERO.toHexString()))
                .andExpect(jsonPath("$.bundles[0].gas_used").value(0))
                .andExpect(jsonPath("$.bundles[0].value").value(100));
    }

    @Test
    void processTraceCallKeepsTheLargestBlockNumberForTheNextBundle() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var recordFile = publishFixtureBlock();
        final var largest = BlockOverride.builder().blockNumber(Long.MAX_VALUE).build();
        final var number = getContractCallRequest(contract.call_getBlockNumber(), contract);
        final var time = getContractCallRequest(contract.call_getBlockTimestamp(), contract);

        final var result =
                trace(traceRequest(bundle(largest, number, time), bundle(BlockOverride.EMPTY, number, time)));

        // No block follows the largest one, so the next bundle stays at it, one block period later.
        final long blockTime = recordFile.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        assertSuccessful(result, 4);
        assertThat(result)
                .extracting(action -> decodedUint256(action.getOutput()).longValueExact())
                .containsExactly(Long.MAX_VALUE, blockTime, Long.MAX_VALUE, blockTime + blockPeriodSeconds());
    }

    @Test
    void processTraceCallAppliesTheBlockOverrideOfEachBundle() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        publishFixtureBlock();
        final long firstTime = 1_793_619_195L;
        final var first =
                BlockOverride.builder().blockNumber(80L).time(firstTime).build();
        final var second = BlockOverride.builder().blockNumber(90L).build();
        final var number = getContractCallRequest(contract.call_getBlockNumber(), contract);
        final var time = getContractCallRequest(contract.call_getBlockTimestamp(), contract);

        final var result = trace(traceRequest(
                bundle(first, number, time), bundle(second, number, time), bundle(BlockOverride.EMPTY, number, time)));

        // An unset time is one block period later for every block number the bundle moves ahead.
        final long blockPeriod = blockPeriodSeconds();
        assertSuccessful(result, 6);
        assertThat(result)
                .extracting(action -> decodedUint256(action.getOutput()).longValueExact())
                .containsExactly(80L, firstTime, 90L, firstTime + 10 * blockPeriod, 91L, firstTime + 11 * blockPeriod);
    }

    @Test
    void processTraceCallAdvancesTheBlockForEveryBundleWithoutAnOverride() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var recordFile = publishFixtureBlock();
        final var number = getContractCallRequest(contract.call_getBlockNumber(), contract);
        final var time = getContractCallRequest(contract.call_getBlockTimestamp(), contract);
        final var empty = BlockOverride.EMPTY;

        final var result =
                trace(traceRequest(bundle(empty, number, time), bundle(empty, number, time), bundle(empty, number)));

        // The first bundle runs in the selected block, as a single debug_traceCall does.
        final long block = recordFile.getIndex();
        final long blockTime = recordFile.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        assertSuccessful(result, 5);
        assertThat(result)
                .extracting(action -> decodedUint256(action.getOutput()).longValueExact())
                .containsExactly(block, blockTime, block + 1, blockTime + blockPeriodSeconds(), block + 2);
    }

    @ParameterizedTest
    @CsvSource({"earliest, 12", "latest, 5"})
    void processTraceCallUsesTheBlockPeriodOfTheSelectedBlock(final String block, final long period) {
        final long firstBlock = genesisRecordFile.getIndex();
        final var latest = domainBuilder
                .recordFile()
                .customize(r -> r.index(firstBlock + 100L))
                .persist();
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();
        final var selected = "latest".equals(block) ? latest : genesisRecordFile;
        final var contract = "0x00000000000000000000000000000000000b0009";
        final var code = new StateOverride();
        code.setAddress(contract);
        // TIMESTAMP PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN: returns block.timestamp.
        code.setCode("0x4260005260206000f3");
        final var time = new ContractCallRequest();
        time.setTo(contract);
        final var request = traceRequest(bundle(BlockOverride.EMPTY, time), bundle(BlockOverride.EMPTY, time));
        request.setBlock(BlockType.of(block));
        request.setStateOverrides(List.of(code));
        evmProperties.setBlockPeriods(
                new TreeMap<>(Map.of(firstBlock, Duration.ofSeconds(12L), firstBlock + 100L, Duration.ofSeconds(5L))));

        final var result = trace(request);

        final long blockTime = selected.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        assertSuccessful(result, 2);
        assertThat(result)
                .extracting(action -> decodedUint256(action.getOutput()).longValueExact())
                .containsExactly(blockTime, blockTime + period);
    }

    @Test
    void processTraceCallKeepsTheBundleBlockOverrideAfterARevert() {
        final var evmCodes = testWeb3jService.deploy(EvmCodes::deploy);
        final var ethCall = testWeb3jService.deploy(EthCall::deploy);
        final var recordFile = publishFixtureBlock();
        final var override = BlockOverride.builder().blockNumber(80L).build();
        final var number = getContractCallRequest(evmCodes.call_getBlockNumber(), evmCodes);
        final var revert = getContractCallRequest(ethCall.send_testRevert(), ethCall);

        // The reverted transaction is rolled back in the middle of the overridden bundle, and at its end.
        final var result = trace(
                traceRequest(bundle(override, number, revert, number, revert), bundle(BlockOverride.EMPTY, number)));

        assertThat(result).hasSize(5);
        for (final int reverted : new int[] {1, 3}) {
            assertThat(result.get(reverted).getError()).isEqualTo("execution reverted");
            assertThat(result.get(reverted).getRevertReason()).isEqualTo("Custom revert message");
        }
        assertThat(decodedUint256(result.get(0).getOutput())).isEqualTo(BigInteger.valueOf(80L));
        assertThat(decodedUint256(result.get(2).getOutput())).isEqualTo(BigInteger.valueOf(80L));
        assertThat(decodedUint256(result.get(4).getOutput())).isEqualTo(BigInteger.valueOf(81L));
    }

    @Test
    void processTraceCallKeepsTheTransactionIndexStateUnderABundleBlockOverride() {
        final var block = persistBlock(15L, 1_000L, 3_000L, 1_000L, 2_000L);
        final var override =
                BlockOverride.builder().blockNumber(80L).time(1_793_619_195L).build();
        final var timestamps = new ArrayList<Optional<Long>>();
        final var lastBlockNumbers = new ArrayList<Long>();
        stubExecution(context -> {
            timestamps.add(context.getTimestamp());
            final BlockInfo blockInfo = state.getReadableStates(BlockRecordService.NAME)
                    .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                    .get();
            lastBlockNumbers.add(blockInfo.lastBlockNumber());
        });
        final var request = traceRequest(bundle(override, transaction()), bundle(BlockOverride.EMPTY, transaction()));
        request.setBlock(block);
        request.setTransactionIndex(1);

        trace(request);

        // The override changes only the EVM block header. Both bundles read the state after the first transaction of
        // the block, and the bundle without an override runs in the block after the overridden one.
        assertThat(timestamps).containsExactly(Optional.of(1_001L), Optional.of(1_001L));
        assertThat(lastBlockNumbers).containsExactly(79L, 80L);
    }

    @Test
    void processOpcodeCallMapsRevertedActionsToCorrectDepths() {
        // Given – one unique revert message per action, 8 total
        setOpcodeEndpoint();
        stubNestedRevertSimulation();
        final var timestamp = domainBuilder.timestamp();
        final long payerAccountId = domainBuilder.id();
        final var revertedActions = buildRevertedActions(timestamp);

        when(contractActionRepository.findFailedSystemActionsByConsensusTimestamp(timestamp, payerAccountId))
                .thenReturn(revertedActions);

        final var opcodeContext = new OpcodeContext(
                new OpcodeRequest(new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), false, false, false),
                0,
                new OpcodesProperties());

        final var params = ContractDebugParameters.builder()
                .block(BlockType.LATEST)
                .callData(new byte[0])
                .consensusTimestamp(timestamp)
                .payerAccountId(payerAccountId)
                .gas(TRANSACTION_GAS_LIMIT)
                .receiver(Address.ZERO)
                .sender(Address.ZERO)
                .value(0L)
                .build();

        // When – processOpcodeCall is invoked for real; only TransactionExecutionService is simulated
        final var result =
                ContractCallContext.run(ctx -> contractDebugService.processOpcodeCall(params, opcodeContext));

        // Then
        final var opcodes = result.opcodes();
        assertThat(opcodes).hasSize(NUM_DEPTHS * ACTIONS_PER_DEPTH);

        // Verify that each opcode carries the revert reason from the correct depth and position
        var opcodeIndex = 0;
        for (var depth = 1; depth <= NUM_DEPTHS; depth++) {
            for (var actionIndex = 0; actionIndex < ACTIONS_PER_DEPTH; actionIndex++) {
                final var opcode = opcodes.get(opcodeIndex);
                final String expectedReason = expectedRevertReason(depth, actionIndex);

                assertThat(opcode.getDepth())
                        .as("opcode[%d] should belong to frame depth %d", opcodeIndex, depth)
                        .isEqualTo(depth);
                assertThat(opcode.getReason())
                        .as(
                                "opcode[%d] at depth %d, action %d should carry the expected revert reason",
                                opcodeIndex, depth, actionIndex)
                        .isEqualTo(expectedReason);

                opcodeIndex++;
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false, CALL, 1", "true, false, STATICCALL, 0", "false, true, CALL, 0"})
    void processTraceCallReturnsTheRecordedActions(
            final boolean onlyTopCall, final boolean shareWritableState, final TypeEnum type, final int nestedCount) {
        final var nestedActions = Collections.nCopies(nestedCount, action("0x01", TypeEnum.CALL));
        final var topLevelAction = action("0x02", type).calls(nestedActions);
        stubActions(topLevelAction);
        // A single transaction leaves no writes for another one, so it may share its writable state.
        evmProperties.setSharedWritableState(shareWritableState);
        final var request = emptyCalls(1);
        request.setOnlyTopCall(onlyTopCall);

        final var result = trace(request);

        assertThat(result).containsExactly(topLevelAction);
        assertThat(result.getFirst().getCalls()).containsExactlyElementsOf(nestedActions);
    }

    @Test
    void processTraceCallRecordsItsOwnCallTypeInTheMetrics() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var transaction = getContractCallRequest(contract.call_multiplySimpleNumbers(), contract);
        publishFixtureBlock();
        meterRegistry.clear(); // The contract deploy increases the gas limit metric

        trace(traceRequest(transaction, transaction));

        assertThat(counter(ContractCallService.EVM_INVOCATION_METRIC, "ETH_DEBUG_TRACE_CALL"))
                .isNotNull()
                .extracting(Counter::count)
                .isEqualTo(2.0);
        assertThat(counter(ContractCallService.GAS_LIMIT_METRIC, "ETH_DEBUG_TRACE_CALL"))
                .isNotNull()
                .extracting(Counter::count)
                .isEqualTo(2.0 * transaction.getGas());
        assertThat(counter(ContractCallService.EVM_INVOCATION_METRIC, "ETH_CALL"))
                .isNull();
    }

    @ParameterizedTest
    @MethodSource("nestedCalls")
    void processTraceCallReportsTheFramesAndTheGasOfANestedCall(
            final TypeEnum type, final BiFunction<InternalCaller, String, RemoteFunctionCall<BigInteger>> nestedCall) {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var target = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = nestedCall.apply(contract, target.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();
        final var restoredGas = new ArrayList<Long>();

        final var result = processTraceCall(traceRequest(transaction), restoredGas::add);

        assertThat(result).hasSize(1);
        final var root = result.getFirst();
        assertThat(root.getTo()).isEqualToIgnoringCase(contract.getContractAddress());
        assertThat(root.getCalls()).hasSize(1);
        // A delegate call reports the address whose code runs, and the contract that made it as its caller.
        final var call = root.getCalls().getFirst();
        assertThat(call.getType()).isEqualTo(type);
        assertThat(call.getFrom()).isEqualTo(root.getTo());
        assertThat(call.getTo()).isEqualToIgnoringCase(target.getContractAddress());
        // The root holds the gas limit and the gas charged for the transaction, intrinsic gas included. A nested
        // call holds the gas of its own frame.
        assertThat(root.getGas()).isEqualTo(TRANSACTION_GAS_LIMIT);
        assertThat(root.getGasUsed()).isGreaterThan(21_000L).isLessThan(TRANSACTION_GAS_LIMIT);
        assertThat(restoredGas).containsExactly(TRANSACTION_GAS_LIMIT - root.getGasUsed());
        assertThat(call.getGas()).isLessThan(TRANSACTION_GAS_LIMIT);
        assertThat(call.getGasUsed()).isNotNull().isLessThan(root.getGasUsed());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void processTraceCallIntegrationOnlyTopCall(final int transactionCount) {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var functionCall = contract.call_callNonExisting(contract.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();
        final var transactions = new ContractCallRequest[transactionCount];
        Arrays.fill(transactions, transaction);
        final var topCallsOnlyRequest = traceRequest(transactions);
        topCallsOnlyRequest.setOnlyTopCall(true);

        final var allActions = trace(traceRequest(transaction));
        final var topCallsOnly = trace(topCallsOnlyRequest);

        assertThat(allActions).hasSize(1);
        assertThat(allActions.getFirst().getCalls()).isNotEmpty();
        assertThat(topCallsOnly).hasSize(transactionCount).allSatisfy(action -> {
            assertThat(action.getCalls()).isNullOrEmpty();
            assertThat(action.getTo()).isEqualTo(allActions.getFirst().getTo());
        });
    }

    @Test
    void processTraceCallAppliesMultipleStateOverrides() {
        final var contract = testWeb3jService.deployWithoutPersist(EthCall::deploy);
        final var account = toAddress(9001L);
        final var functionCall = contract.call_getAccountBalance(account.toHexString());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var codeOverride = new StateOverride();
        codeOverride.setAddress(contract.getContractAddress().toLowerCase());
        codeOverride.setCode(BytecodeUtils.extractRuntimeBytecode(EthCall.BINARY));
        final var balanceOverride = balanceOverride(account, 100L);

        final var request = traceRequest(transaction);
        request.setStateOverrides(List.of(codeOverride, balanceOverride));
        final var result = trace(request);

        assertSuccessful(result, 1);
        assertThat(result.getFirst().getTo()).isEqualToIgnoringCase(contract.getContractAddress());
        assertThat(decodedUint256(result.getFirst().getOutput())).isEqualTo(BigInteger.valueOf(100L));
    }

    @Test
    void processTraceCallManyAppliesMultipleStateOverrides() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var firstAccount = toAddress(9001L);
        final var secondAccount = toAddress(9002L);
        final var firstCall =
                getContractCallRequest(contract.call_getAccountBalance(firstAccount.toHexString()), contract);
        final var secondCall =
                getContractCallRequest(contract.call_getAccountBalance(secondAccount.toHexString()), contract);
        publishFixtureBlock();

        final var request = traceRequest(firstCall, secondCall);
        request.setStateOverrides(List.of(balanceOverride(firstAccount, 100L), balanceOverride(secondAccount, 200L)));
        final var result = trace(request);

        assertSuccessful(result, 2);
        assertThat(decodedUint256(result.get(0).getOutput())).isEqualTo(BigInteger.valueOf(100L));
        assertThat(decodedUint256(result.get(1).getOutput())).isEqualTo(BigInteger.valueOf(200L));
    }

    /** A top-level creation records its initcode: the deployment bytecode followed by the constructor arguments. */
    @Test
    void processTraceCallRecordsTheInitcodeOfATopLevelCreation() {
        final var initcode =
                "0x" + TestContract.BINARY + FunctionEncoder.encodeConstructor(List.of(new Utf8String("traced")));
        final var transaction = transaction();
        transaction.setData(initcode);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction));

        assertSuccessful(result, 1);
        final var creation = result.getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE);
        assertThat(creation.getInput()).isEqualToIgnoringCase(initcode);
        assertThat(creation.getOutput()).hasSizeGreaterThan(2);
    }

    @Test
    void processTraceCallRecordsANestedCreate2WithTheNewContractAddress() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var transaction = getContractCallRequest(contract.call_deployViaCreate2(), contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction));

        assertSuccessful(result, 1);
        final var root = result.getFirst();
        assertThat(root.getCalls()).hasSize(1);
        final var creation = root.getCalls().getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE2);
        assertThat(creation.getError()).isNull();
        assertThat(creation.getFrom()).isEqualTo(root.getTo());
        assertThat(creation.getGasUsed()).isPositive();
        // The call returns the address of the contract it created, and the creation returns its runtime bytecode.
        assertThat(root.getOutput()).endsWithIgnoringCase(creation.getTo().substring(2));
        assertThat(creation.getOutput()).hasSizeGreaterThan(2);
        // The creation frame runs its initcode, which embeds the runtime bytecode it deploys.
        assertThat(creation.getInput())
                .containsIgnoringCase(creation.getOutput().substring(2));
    }

    /** The code deposit is charged after the init code returns, and a nested creation reports it in its gas used. */
    @Test
    void processTraceCallChargesTheCodeDepositToANestedCreation() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var transaction = getContractCallRequest(contract.call_deployViaCreate2(), contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction));

        assertSuccessful(result, 1);
        final var creation = result.getFirst().getCalls().getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE2);
        final long runtimeCodeSize = Bytes.fromHexString(creation.getOutput()).size();
        assertThat(runtimeCodeSize).isPositive();
        assertThat(creation.getGasUsed())
                .isGreaterThan(CODE_DEPOSIT_GAS_PER_BYTE * runtimeCodeSize)
                .isLessThanOrEqualTo(creation.getGas());
    }

    @Test
    void processTraceCallClosesANestedTransferWhoseLazyCreationFails() {
        final var nonExistingAddress = toAddress(domainBuilder.entityId()).toHexString();

        final var root = traceTransferTo(nonExistingAddress);

        // The transfer never runs an opcode, so only the account creation hook can close it.
        final var transfer = root.getCalls().getFirst();
        assertThat(transfer.getError()).isEqualTo("INVALID_ALIAS_KEY");
        assertThat(transfer.getGasUsed()).isEqualTo(transfer.getGas());
        assertThat(root.getError()).isNull();
        assertThat(root.getGasUsed()).isLessThan(root.getGas());
    }

    @Test
    void processTraceCallClosesBothFramesWhenATransferToATokenAddressHalts() {
        final var tokenAddress = toAddress(fungibleTokenPersist().getTokenId()).toHexString();

        final var root = traceTransferTo(tokenAddress);

        // Neither frame runs another opcode. The executor halts the transfer, then the frame that made it.
        final var transfer = root.getCalls().getFirst();
        assertThat(transfer.getError()).isEqualTo("INVALID_CONTRACT_ID");
        assertThat(transfer.getGasUsed()).isEqualTo(transfer.getGas());
        assertThat(root.getError()).isEqualTo("INVALID_CONTRACT_ID");
        assertThat(root.getGasUsed()).isEqualTo(root.getGas());
        assertThat(root.getOutput()).isEqualTo("0x");
    }

    @Test
    void processTraceCallDoesNotRunTransactionsOnceTheTraceIsFull() {
        // The first transaction uses up the action limit of the whole request.
        stubExecution(context -> {
            for (int i = 0; i < ActionContext.MAX_ACTIONS; i++) {
                context.getActionContext().addAction(action("0x01", TypeEnum.CALL), 0);
            }
        });
        final var restoredGas = new ArrayList<Long>();

        final var result = processTraceCall(emptyCalls(3), restoredGas::add);

        // Each transaction that was not run still gets its entry, and its whole gas limit back.
        verify(transactionExecutionService).execute(any(), anyLong());
        assertThat(result).hasSize(ActionContext.MAX_ACTIONS + 2);
        assertThat(result.subList(0, ActionContext.MAX_ACTIONS))
                .allSatisfy(action -> assertThat(action.getError()).isNull());
        assertThat(result.subList(ActionContext.MAX_ACTIONS, result.size()))
                .allSatisfy(action -> assertThat(action.getError()).startsWith("Trace truncated"));
        assertThat(restoredGas).containsExactly(2 * TRANSACTION_GAS_LIMIT);
    }

    @Test
    void processTraceCallRejectsMultipleTransactionsWithSharedWritableState() {
        evmProperties.setSharedWritableState(true);

        assertThat(traceFailure(emptyCalls(2), IllegalStateException.class, 2 * TRANSACTION_GAS_LIMIT))
                .hasMessageContaining("sharedWritableState must be disabled");
        verify(transactionExecutionService, never()).execute(any(), anyLong());
    }

    @Test
    void processTraceCallIncludesSha256Precompile() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var functionCall = contract.call_calculateSHA256();
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction));

        assertThat(result).isNotEmpty();
        assertThat(result.getFirst().getCalls())
                .extracting(ActionResponse::getTo)
                .anyMatch(to -> Address.SHA256.toHexString().equalsIgnoreCase(to));
    }

    @Test
    void processTraceCallManyReturnsOneActionPerRequest() {
        final var first = action("0x01", TypeEnum.CALL);
        final var second = action("0x02", TypeEnum.STATICCALL);
        stubActions(first, second);

        assertThat(trace(emptyCalls(2))).containsExactly(first, second);
    }

    // -1 reads the state at the end of the block and 0 the state before it, wherever its transactions are. A positive
    // index N reads state one nanosecond after the Nth EVM transaction of the block in consensus order.
    @ParameterizedTest
    @MethodSource("blocks")
    void processTraceCallReadsTheStateItsTransactionIndexSelects(
            final long consensusEnd, final long[] transactions, final long[] expected) {
        final var block = persistBlock(15L, 1_000L, consensusEnd, transactions);

        // The first of expected is for transaction_index -1, and the index after its last one exceeds the block.
        for (int i = 0; i < expected.length; i++) {
            assertThat(executionTimestamp(block, i - 1)).contains(expected[i]);
        }
        assertThatThrownBy(() -> trace(emptyCalls(block, expected.length - 1, 1)))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("transaction_index exceeds the number of transactions in the block");
    }

    @Test
    void processTraceCallReadsStateAfterTheChildRecordsOfTheNthTransaction() {
        final long first = 1_000L;
        final long second = 3_000L;
        final var block = persistBlock(16L, first, second, first, second);
        persistTransaction(first + 1, first);
        persistTransaction(first + 2, first);

        // Both child records of the first transaction are applied, not only the one at its timestamp plus one.
        assertThat(executionTimestamp(block, 1)).contains(first + 3);
        assertThat(executionTimestamp(block, 2)).contains(second + 1);
    }

    @ParameterizedTest
    @CsvSource({"-1, 3, 1000", "0, 3, -1", "2, 7, 1001"})
    void processTraceCallReadsTheSameStateInEveryTransaction(
            final int transactionIndex, final int transactionCount, final long expectedOffset) {
        final long consensusStart = 1_700_000_000_000_000_000L;
        final long consensusEnd = consensusStart + 1_000L;
        // transaction_index 2 selects the second transaction, which is at the end of the block.
        final var block = persistBlock(16L, consensusStart, consensusEnd, consensusStart, consensusEnd);

        // -1 reads the end of the block, 0 its start, and a positive index the state after that transaction.
        assertThat(executionTimestamps(block, transactionIndex, transactionCount))
                .containsExactlyElementsOf(
                        Collections.nCopies(transactionCount, Optional.of(consensusStart + expectedOffset)));
    }

    @Test
    void processTraceCallRunsEveryTransactionInTheRequestBlock() {
        final var block = persistBlock(40L, 1_000L, 2_000L);
        final var blocks = new ArrayList<BlockType>();
        stubExecution(context -> blocks.add(context.getCallServiceParameters().getBlock()));
        // A transaction's own block is ignored.
        final var first = transaction();
        first.setBlock(BlockType.of("16"));
        final var second = transaction();
        second.setBlock(BlockType.EARLIEST);
        final var request = traceRequest(bundle(BlockOverride.EMPTY, first), bundle(BlockOverride.EMPTY, second));
        request.setBlock(block);

        trace(request);

        assertThat(blocks).containsExactly(block, block);
    }

    // Like eth_call and /simulate, a trace at latest pins no timestamp, so it stays on the current-state path. A
    // transaction_index pins the state it selects inside the latest block, here its start and after its second
    // transaction, the same as with the number of that block.
    @ParameterizedTest
    @CsvSource({
        "latest, -1, 1,",
        "latest, -1, 3,",
        "latest, 0, 2, -1",
        "latest, 2, 1, 2001",
        "pending, 2, 3, 2001",
        "1, 2, 1, 2001"
    })
    void processTraceCallPinsTheStateOfTheLatestBlockOnlyAtATransactionIndex(
            final String block,
            final int transactionIndex,
            final int transactionCount,
            final @Nullable Long expectedOffset) {
        final long consensusStart = genesisRecordFile.getConsensusEnd() + 1_000L;
        persistBlock(1L, consensusStart, consensusStart + 5_000L, consensusStart + 1_000L, consensusStart + 2_000L);
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();
        final var expected = Optional.ofNullable(expectedOffset).map(offset -> consensusStart + offset);

        assertThat(executionTimestamps(BlockType.of(block), transactionIndex, transactionCount))
                .containsExactlyElementsOf(Collections.nCopies(transactionCount, expected));
    }

    @Test
    void processTraceCallRejectsATransactionIndexPastTheLatestBlock() {
        final long consensusStart = genesisRecordFile.getConsensusEnd() + 1_000L;
        persistBlock(1L, consensusStart, consensusStart + 5_000L, consensusStart + 1_000L, consensusStart + 2_000L);
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();

        assertThatThrownBy(() -> trace(emptyCalls(BlockType.LATEST, 3, 1)))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("transaction_index exceeds the number of transactions in the block");
        verify(transactionExecutionService, never()).execute(any(), anyLong());
    }

    @Test
    void processTraceCallRejectsTransactionIndexForUnknownBlock() {
        assertThatThrownBy(() -> trace(emptyCalls(BlockType.of("999999"), 1, 1)))
                .isInstanceOf(BlockNumberNotFoundException.class);
    }

    @Test
    void processTraceCallKeepsStateAcrossBundles() {
        final var stateOverride = stateOverride("00000000000000000000000000000000000004e4");
        final var snapshots = new ArrayList<OverrideSnapshot>();
        stubExecution(context -> {
            snapshots.add(OverrideSnapshot.capture(context));
            if (snapshots.size() == 1) {
                context.getReadCacheState(1).put("previous-trace", "read");
                context.getWriteCacheState(1).put("previous-trace", "write");
            }
            context.getActionContext().addAction(action("0x0" + snapshots.size(), TypeEnum.CALL), 0);
        });
        final var request = emptyCalls(4);
        request.setBlock(persistBlock(40L, 1_000L, 2_000L));
        request.setStateOverrides(List.of(stateOverride));

        final var result = trace(request);

        assertThat(result).hasSize(4);
        assertThat(snapshots).hasSize(4);

        final var firstInBundle = snapshots.get(0);
        assertThat(firstInBundle.stateOverrides()).containsExactly(stateOverride);
        assertThat(firstInBundle.readValue()).isNull();

        // The first transaction's write is committed into the read cache, replacing the value it read, and every later
        // transaction starts with an empty write cache.
        for (final var later : snapshots.subList(1, snapshots.size())) {
            assertThat(later.stateOverrides()).containsExactly(stateOverride);
            assertThat(later.readValue()).isEqualTo("write");
            assertThat(later.writeLeaked()).isFalse();
        }
    }

    @Test
    void processTraceCallReportsAFailureBeforeTheEvmOnItsTransaction() {
        final var first = action("0x01", TypeEnum.CALL);
        final var last = action("0x03", TypeEnum.CALL);
        stubExecutions(List.of(
                records(first),
                (_, _) -> {
                    throw new MirrorEvmTransactionException(PAYER_ACCOUNT_NOT_FOUND, "sender not found", "0x");
                },
                records(last)));
        final var sender = toAddress(1_250L).toHexString();
        final var receiver = toAddress(1_252L).toHexString();
        final var failed = transaction();
        failed.setData("0x1234");
        failed.setFrom(sender);
        failed.setTo(receiver);
        failed.setValue(7L);

        final var result = trace(traceRequest(transaction(), failed, transaction()));

        // The failed transaction has no frame, so its action holds the request values. The ones around it are traced.
        assertThat(result).hasSize(3);
        assertThat(result.getFirst()).isSameAs(first);
        assertThat(result.getLast()).isSameAs(last);
        assertThat(result.get(1))
                .returns(PAYER_ACCOUNT_NOT_FOUND.name(), ActionResponse::getError)
                .returns(sender, ActionResponse::getFrom)
                .returns(receiver, ActionResponse::getTo)
                .returns(TypeEnum.CALL, ActionResponse::getType)
                .returns("0x1234", ActionResponse::getInput)
                .returns("0x", ActionResponse::getOutput)
                .returns(TRANSACTION_GAS_LIMIT, ActionResponse::getGas)
                .returns(0L, ActionResponse::getGasUsed)
                .returns(7L, ActionResponse::getValue)
                .returns(List.of(), ActionResponse::getCalls);
    }

    @Test
    void processTraceCallReportsAFailedCreationFromTheDefaultPayer() {
        stubExecution(_ -> {
            throw new MirrorEvmTransactionException(INSUFFICIENT_PAYER_BALANCE, StringUtils.EMPTY, StringUtils.EMPTY);
        });

        // An empty "to" is a contract creation, and an empty "from" is the default payer.
        assertThat(trace(emptyCalls(1)))
                .singleElement()
                .returns(INSUFFICIENT_PAYER_BALANCE.name(), ActionResponse::getError)
                .returns(treasuryAddress, ActionResponse::getFrom)
                .returns(null, ActionResponse::getTo)
                .returns(TypeEnum.CREATE, ActionResponse::getType);
    }

    @Test
    void processTraceCallFailsOnAServerFailure() {
        stubExecutions(List.of(records(action("0x01", TypeEnum.CALL)), (_, _) -> {
            throw new MirrorEvmTransactionException(FAIL_INVALID, StringUtils.EMPTY, StringUtils.EMPTY);
        }));
        final var failed = transaction();
        failed.setGas(TRANSACTION_GAS_LIMIT / 2);
        final var skipped = transaction();
        skipped.setGas(TRANSACTION_GAS_LIMIT / 4);

        // The unused two thirds of the transaction that ran, and the whole gas limit of the other two.
        final long refundableGas =
                TRANSACTION_GAS_LIMIT * 2 / 3 + TRANSACTION_GAS_LIMIT / 2 + TRANSACTION_GAS_LIMIT / 4;
        final var thrown = traceFailure(
                traceRequest(transaction(), failed, skipped), MirrorEvmTransactionException.class, refundableGas);

        assertThat(thrown.getResponseCode()).isEqualTo(FAIL_INVALID);
        verify(transactionExecutionService, times(2)).execute(any(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processTraceCallFailsOnAServerFailureThatReturnsAResult(final boolean recordsAction) {
        // A failure with a contract result is returned by the executor rather than thrown.
        final var statuses = new ArrayDeque<>(List.of(SUCCESS, FAIL_INVALID));
        doAnswer(invocation -> {
                    final var status = statuses.remove();
                    if (status == SUCCESS || recordsAction) {
                        ContractCallContext.get().getActionContext().addAction(action("0x01", TypeEnum.CALL), 0);
                    }
                    final long gasLimit = invocation.getArgument(1);
                    return transactionResult(status, gasLimit / 3);
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        final var failed = transaction();
        failed.setGas(TRANSACTION_GAS_LIMIT / 2);
        final var skipped = transaction();
        skipped.setGas(TRANSACTION_GAS_LIMIT / 4);

        // The unused two thirds of the transaction that ran, and the whole gas limit of the other two.
        final long refundableGas =
                TRANSACTION_GAS_LIMIT * 2 / 3 + TRANSACTION_GAS_LIMIT / 2 + TRANSACTION_GAS_LIMIT / 4;
        final var thrown = traceFailure(
                traceRequest(transaction(), failed, skipped), MirrorEvmTransactionException.class, refundableGas);

        assertThat(thrown.isServerError()).isTrue();
        assertThat(thrown.getResponseCode()).isEqualTo(FAIL_INVALID);
        verify(transactionExecutionService, times(2)).execute(any(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processTraceCallReportsAFailureThatRecordedNoAction(final boolean recordsAction) {
        // A failed pre-check, such as a sender that cannot pay for the gas, never reaches the EVM.
        final var reverted = action("0x01", TypeEnum.CALL);
        doAnswer(_ -> {
                    if (recordsAction) {
                        ContractCallContext.get().getActionContext().addAction(reverted, 0);
                    }
                    return transactionResult(INSUFFICIENT_PAYER_BALANCE, 0L);
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var result = trace(emptyCalls(1));

        if (recordsAction) {
            assertThat(result).containsExactly(reverted);
            return;
        }
        assertThat(result)
                .singleElement()
                .returns(INSUFFICIENT_PAYER_BALANCE.name(), ActionResponse::getError)
                .returns(0L, ActionResponse::getGasUsed);
    }

    @Test
    void processTraceCallTimesOutWhenTheConsensusNodeFailsPastTheDeadline() {
        final var response = actionsApi().getResponse();
        final var timeout = response.getTimeout();
        response.setTimeout(Duration.ofSeconds(1L));
        final var first = action("0x01", TypeEnum.CALL);
        stubExecutions(List.of(records(first), (context, _) -> {
            // A query of the consensus node passes the deadline, which it reports as a failed transaction.
            while (!context.getActionContext().isDeadlineExceeded()) {
                Thread.onSpinWait();
            }
            throw new MirrorEvmTransactionException(FAIL_INVALID, StringUtils.EMPTY, StringUtils.EMPTY);
        }));

        try {
            final long unusedGas = TRANSACTION_GAS_LIMIT - TRANSACTION_GAS_LIMIT / 3;
            final var thrown =
                    traceFailure(emptyCalls(2), TraceTimeoutException.class, unusedGas + TRANSACTION_GAS_LIMIT);
            assertThat(thrown.getActionResponses()).containsExactly(first);
        } finally {
            response.setTimeout(timeout);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processTraceCallTimesOutWhenTheDatabaseCancelsAQuery(final boolean throwsFailure) {
        // A precompile query past the statement timeout fails the call, which then looks like an ordinary revert.
        final var first = action("0x01", TypeEnum.CALL);
        final var reverted = action("0x02", TypeEnum.CALL);
        stubExecutions(List.of(records(first), (context, gasLimit) -> {
            context.getActionContext().addAction(reverted, 0);
            context.setQueryCanceled(true);
            if (throwsFailure) {
                throw new MirrorEvmTransactionException(CONTRACT_REVERT_EXECUTED, StringUtils.EMPTY, StringUtils.EMPTY);
            }
            return gasLimit / 3;
        }));

        final var thrown = catchThrowableOfType(TraceTimeoutException.class, () -> trace(emptyCalls(2)));

        assertThat(thrown.getActionResponses()).containsExactly(first, reverted);
    }

    @Test
    void processTraceCallRefundsUnusedGasOfAFailedTransactionAndRunsTheRest() {
        // Each transaction uses a third of its gas. The second one fails, and the third still runs.
        final var last = action("0x03", TypeEnum.CALL);
        stubExecutions(List.of(
                records(action("0x01", TypeEnum.CALL)),
                (_, gasLimit) -> {
                    throw new MirrorEvmTransactionException(
                            PAYER_ACCOUNT_NOT_FOUND.name(),
                            "sender not found",
                            "0x",
                            transactionResult(PAYER_ACCOUNT_NOT_FOUND, gasLimit / 3));
                },
                records(last)));
        final var failed = transaction();
        failed.setGas(TRANSACTION_GAS_LIMIT / 2);
        final var third = transaction();
        third.setGas(TRANSACTION_GAS_LIMIT / 4);
        final var request = traceRequest(
                bundle(BlockOverride.EMPTY, transaction()),
                bundle(BlockOverride.EMPTY, failed),
                bundle(BlockOverride.EMPTY, third));
        final var restoredGas = new ArrayList<Long>();

        final var result = processTraceCall(request, restoredGas::add);

        // The unused two thirds of every transaction, the failed one included.
        assertThat(restoredGas)
                .containsExactly(TRANSACTION_GAS_LIMIT * 2 / 3
                        + TRANSACTION_GAS_LIMIT / 2 * 2 / 3
                        + (TRANSACTION_GAS_LIMIT / 4 - TRANSACTION_GAS_LIMIT / 4 / 3));
        assertThat(result).hasSize(3);
        assertThat(result.get(1).getError()).isEqualTo(PAYER_ACCOUNT_NOT_FOUND.name());
        assertThat(result.getLast()).isSameAs(last);
        verify(transactionExecutionService, times(3)).execute(any(), anyLong());
    }

    @Test
    void processTraceCallRefundsUnusedGasOfEveryTransaction() {
        // Each transaction uses a third of its gas.
        stubGasUsed((_, gasLimit) -> gasLimit / 3);
        final var restoredGas = new ArrayList<Long>();

        processTraceCall(emptyCalls(3), restoredGas::add);

        assertThat(restoredGas).containsExactly(3 * TRANSACTION_GAS_LIMIT * 2 / 3);
    }

    @Test
    void processTraceCallRestoresAllGasWhenFailingBeforeExecution() {
        // An address that is not hex fails while the state overrides are read, before any transaction starts.
        final var request = emptyCalls(2);
        request.setStateOverrides(List.of(stateOverride("0xzz")));

        traceFailure(request, NumberFormatException.class, 2 * TRANSACTION_GAS_LIMIT);

        verify(transactionExecutionService, never()).execute(any(), anyLong());
    }

    @ParameterizedTest
    @MethodSource("timeouts")
    void processTraceCallTimesOutWithTheActionsSoFar(
            final List<Execution> executions, final List<ActionResponse> actions, final long refundableGas) {
        stubExecutions(executions);

        final var thrown = traceFailure(emptyCalls(3), TraceTimeoutException.class, refundableGas);

        assertThat(thrown.getActionResponses()).containsExactlyElementsOf(actions);
        verify(transactionExecutionService, times(executions.size())).execute(any(), anyLong());
    }

    static void assertSuccessful(final List<ActionResponse> actions, final int count) {
        assertThat(actions)
                .hasSize(count)
                .allSatisfy(action -> assertThat(action.getError()).isNull());
    }

    static BigInteger decodedUint256(final String output) {
        return Bytes.fromHexString(output).toBigInteger();
    }

    /** A request at {@code latest} with one bundle that holds {@code transactions}. */
    static ActionTraceRequest traceRequest(final ContractCallRequest... transactions) {
        return traceRequest(bundle(BlockOverride.EMPTY, transactions));
    }

    /**
     * Overrides the parent spy answer for {@code TransactionExecutionService.execute()} to simulate four nested EVM
     * frames, each containing two reverted system-contract calls.  The doAnswer runs after
     * {@link ContractDebugService#processOpcodeCall} has already called {@code setActions()}, so the
     * {@link OpcodeContext} is fully populated with the mocked actions when we consume them here.
     */
    private void stubNestedRevertSimulation() {
        doAnswer(invocation -> {
                    final var ctx = ContractCallContext.get();
                    final var opcodeContext = ctx.getOpcodeContext();

                    // Simulate 4 nested frames, each with 2 reverted calls to a Hedera system contract.
                    for (var depth = 1; depth <= NUM_DEPTHS; depth++) {
                        for (var i = 0; i < ACTIONS_PER_DEPTH; i++) {
                            final var action = opcodeContext.consumeNextFailedActionAtDepth(depth);
                            final var reason = (action != null && action.hasRevertReason())
                                    ? BytesDecoder.getAbiEncodedRevertReason(
                                            new String(action.getResultData(), StandardCharsets.UTF_8))
                                    : null;
                            opcodeContext.addOpcodes(new Opcode()
                                    .depth(depth)
                                    .reason(reason)
                                    .pc(0)
                                    .op("CALL")
                                    .gas(TRANSACTION_GAS_LIMIT)
                                    .gasCost(0L)
                                    .stack(Collections.emptyList())
                                    .memory(Collections.emptyList())
                                    .storage(Collections.emptyMap()));
                        }
                    }

                    return new EvmTransactionResult(ResponseCodeEnum.SUCCESS, null);
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
    }

    /**
     * Builds a flat list of reverted {@link ContractAction} records: 2 actions at each of 4 call depths (depths 1–4),
     * ordered so that {@link OpcodeContext#setActions} will sort them correctly within each depth bucket.
     */
    private List<ContractAction> buildRevertedActions(final long consensusTimestamp) {
        final var actions = new ArrayList<ContractAction>(NUM_DEPTHS * ACTIONS_PER_DEPTH);
        for (int depth = 1; depth <= NUM_DEPTHS; depth++) {
            for (int actionIndex = 0; actionIndex < ACTIONS_PER_DEPTH; actionIndex++) {
                actions.add(ContractAction.builder()
                        .callDepth(depth)
                        .index(actionIndex)
                        .callType(SYSTEM.getNumber())
                        .resultDataType(REVERT_REASON.getNumber())
                        .resultData(revertReasonBytes(depth, actionIndex))
                        .consensusTimestamp(consensusTimestamp)
                        .gas(TRANSACTION_GAS_LIMIT)
                        .gasUsed(0L)
                        .value(0L)
                        .build());
            }
        }
        return actions;
    }

    private byte[] revertReasonBytes(final int depth, final int actionIndex) {
        return revertMessage(depth, actionIndex).getBytes(StandardCharsets.UTF_8);
    }

    private String revertMessage(final int depth, final int actionIndex) {
        return "Reverted at depth " + depth + ", action " + actionIndex;
    }

    private String expectedRevertReason(final int depth, final int actionIndex) {
        return BytesDecoder.getAbiEncodedRevertReason(revertMessage(depth, actionIndex));
    }

    private static ActionResponse action(final String from, final TypeEnum type) {
        return new ActionResponse().from(from).to("0x03").type(type).gas(0L).gasUsed(0L);
    }

    private ApiProperties actionsApi() {
        // getApi() falls back to a shared default when an endpoint is not configured, which must not be changed.
        return web3Properties.getApi().computeIfAbsent(ACTIONS, _ -> new ApiProperties());
    }

    /** Posts a raw JSON body to the real actions endpoint with every trace feature enabled. */
    private ResultActions actionsCall(final String body) throws Exception {
        actionsApi().setEnabled(true);
        web3Properties.setEnableBlockOverrides(true);
        evmProperties.setTraceMultipleTransactions(true);
        return mockMvc.perform(post(ACTIONS_URI)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static StateOverride balanceOverride(final Address address, final long balance) {
        final var override = new StateOverride();
        override.setAddress(address.toHexString());
        override.setBalance(balance);
        return override;
    }

    /**
     * The end of a block that starts at 1,000, its transactions with one before its start and one after its end, and
     * the state timestamps that transaction_index -1, 0, 1 and so on select in it.
     */
    private static Stream<Arguments> blocks() {
        return Stream.of(
                argumentSet(
                        "transactions at the start and the end of the block",
                        5_000L,
                        new long[] {3_000L, 5_000L, 1_000L, 4_000L, 2_000L, 999L, 5_001L},
                        new long[] {5_000L, 999L, 1_001L, 2_001L, 3_001L, 4_001L, 5_001L}),
                argumentSet(
                        "transactions inside the block", 9_000L, new long[] {4_000L, 2_500L, 999L, 9_001L}, new long[] {
                            9_000L, 999L, 2_501L, 4_001L
                        }));
    }

    private long blockPeriodSeconds() {
        return evmProperties
                .getVersionedConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .blockPeriod()
                .toSeconds();
    }

    private static ActionTraceBundle bundle(
            final BlockOverride blockOverride, final ContractCallRequest... transactions) {
        final var bundle = new ActionTraceBundle();
        // Its own copy, as the trace completes the block number and time.
        bundle.setBlockOverride(blockOverride.toBuilder().build());
        bundle.setTransactions(List.of(transactions));
        return bundle;
    }

    private @Nullable Counter counter(final String metric, final String callType) {
        return meterRegistry
                .find(metric)
                .tag(ContractCallService.TAG_TYPE, callType)
                .counter();
    }

    /** A request at {@code latest} with one bundle of {@code count} empty calls. */
    private static ActionTraceRequest emptyCalls(final int count) {
        final var transactions = new ContractCallRequest[count];
        Arrays.setAll(transactions, _ -> transaction());
        return traceRequest(transactions);
    }

    /** {@code count} empty calls in one bundle, which run at {@code transactionIndex} of {@code block}. */
    private static ActionTraceRequest emptyCalls(final BlockType block, final int transactionIndex, final int count) {
        final var request = emptyCalls(count);
        request.setBlock(block);
        request.setTransactionIndex(transactionIndex);
        return request;
    }

    private Optional<Long> executionTimestamp(final BlockType block, final int transactionIndex) {
        final var timestamps = executionTimestamps(block, transactionIndex, 1);
        assertThat(timestamps).hasSize(1);
        return timestamps.getFirst();
    }

    /**
     * Traces {@code count} empty calls at {@code transactionIndex} of {@code block} and returns the state timestamp
     * each one reads. The system files must be read one nanosecond after it.
     */
    private List<Optional<Long>> executionTimestamps(
            final BlockType block, final int transactionIndex, final int count) {
        final var timestamps = new ArrayList<Optional<Long>>();
        stubExecution(context -> {
            final var timestamp = context.getTimestamp();
            timestamps.add(timestamp);
            assertThat(context.getTimestampForSystemFiles()).isEqualTo(timestamp.map(time -> time + 1));
        });
        trace(emptyCalls(block, transactionIndex, count));
        return timestamps;
    }

    private static Stream<Arguments> nestedCalls() {
        final BiFunction<InternalCaller, String, RemoteFunctionCall<BigInteger>> call =
                InternalCaller::call_callExternalFunction;
        final BiFunction<InternalCaller, String, RemoteFunctionCall<BigInteger>> delegateCall =
                InternalCaller::call_delegateCallExternalFunction;
        return Stream.of(
                argumentSet("call", TypeEnum.CALL, call),
                argumentSet("delegate call", TypeEnum.DELEGATECALL, delegateCall));
    }

    /** Persists block {@code index} with a contract call at each of {@code transactionTimestamps}. */
    private BlockType persistBlock(
            final long index, final long consensusStart, final long consensusEnd, final long... transactionTimestamps) {
        domainBuilder
                .recordFile()
                .customize(recordFile ->
                        recordFile.index(index).consensusStart(consensusStart).consensusEnd(consensusEnd))
                .persist();
        for (final long timestamp : transactionTimestamps) {
            persistTransaction(timestamp, null);
        }
        return BlockType.of(Long.toString(index));
    }

    /** Persists a contract call, which is a child record when it has a {@code parentConsensusTimestamp}. */
    private void persistTransaction(final long consensusTimestamp, final @Nullable Long parentConsensusTimestamp) {
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .nonce(parentConsensusTimestamp == null ? 0 : 1)
                        .parentConsensusTimestamp(parentConsensusTimestamp)
                        .type(CONTRACTCALL.getProtoId()))
                .persist();
    }

    private RecordFile publishFixtureBlock() {
        // Fixture deployments happen after the genesis record file. Publish a block containing that state.
        final var recordFile = domainBuilder.recordFile().persist();
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();
        return recordFile;
    }

    /** Records {@code action} as the root action of its transaction, and uses a third of the transaction's gas. */
    private static Execution records(final ActionResponse action) {
        return (context, gasLimit) -> {
            context.getActionContext().addAction(action, 0);
            return gasLimit / 3;
        };
    }

    /** Each execution records the next of {@code actions} as the root action of its transaction. */
    private void stubActions(final ActionResponse... actions) {
        final var remaining = new ArrayList<>(List.of(actions));
        stubExecution(context -> {
            final var actionContext = context.getActionContext();
            assertThat(actionContext).isNotNull();
            actionContext.addAction(remaining.removeFirst(), 0);
        });
    }

    /** Runs {@code execution} in place of every transaction, which then succeeds having used all of its gas. */
    private void stubExecution(final Consumer<ContractCallContext> execution) {
        stubGasUsed((context, _) -> {
            execution.accept(context);
            return TRANSACTION_GAS_LIMIT;
        });
    }

    /** Runs the next of {@code executions} in place of each transaction, as {@link #stubGasUsed} does with one. */
    private void stubExecutions(final List<Execution> executions) {
        final var remaining = new ArrayDeque<>(executions);
        stubGasUsed((context, gasLimit) -> remaining.remove().applyAsLong(context, gasLimit));
    }

    /**
     * Runs {@code execution} in place of every transaction. It gets the gas limit of the transaction, which then
     * succeeds having used the gas {@code execution} returns.
     */
    private void stubGasUsed(final ToLongBiFunction<ContractCallContext, Long> execution) {
        doAnswer(invocation -> {
                    final long gasUsed = execution.applyAsLong(ContractCallContext.get(), invocation.getArgument(1));
                    return transactionResult(SUCCESS, gasUsed);
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
    }

    private static Stream<Arguments> timeouts() {
        final var first = action("0x01", TypeEnum.CALL);
        final var second = action("0x02", TypeEnum.CALL);
        final Execution halted = (context, gasLimit) -> {
            context.getActionContext().addAction(second, 0);
            context.getActionContext().setTimedOut(true);
            return gasLimit / 3;
        };
        final Execution failed = (context, gasLimit) -> {
            context.getActionContext().addAction(first, 0);
            context.getActionContext().setTimedOut(true);
            throw new MirrorEvmTransactionException(
                    CONTRACT_EXECUTION_EXCEPTION.name(),
                    "TIMEOUT",
                    "0x",
                    transactionResult(CONTRACT_EXECUTION_EXCEPTION, gasLimit));
        };
        final long unusedGas = TRANSACTION_GAS_LIMIT - TRANSACTION_GAS_LIMIT / 3;
        return Stream.of(
                // Each transaction uses a third of its gas. The tracer halts the second one at the deadline, and the
                // executor returns its result. The unused gas of the two transactions that ran is refundable, plus the
                // whole gas limit of the one that did not.
                argumentSet(
                        "at the deadline",
                        List.of(records(first), halted),
                        List.of(first, second),
                        2 * unusedGas + TRANSACTION_GAS_LIMIT),
                // The tracer halts the first transaction at the deadline, and the executor reports the halted frame as
                // a failure that used all of its gas. Such a failure refunds the configured percent of its gas limit,
                // which is all of it here.
                argumentSet("failure after the deadline", List.of(failed), List.of(first), 3 * TRANSACTION_GAS_LIMIT),
                // The interrupted transaction has no result, so its whole gas limit is refundable like the one that
                // did not run.
                argumentSet(
                        "query timeout",
                        List.of(records(first), QUERY_TIMEOUT),
                        List.of(first),
                        unusedGas + 2 * TRANSACTION_GAS_LIMIT));
    }

    private List<ActionResponse> trace(final ActionTraceRequest request) {
        return processTraceCall(request, _ -> {});
    }

    /**
     * Runs {@code request}, which must fail with a {@code type} and restore {@code refundableGas}, and returns the
     * failure.
     */
    private <T extends Throwable> T traceFailure(
            final ActionTraceRequest request, final Class<T> type, final long refundableGas) {
        final var restoredGas = new ArrayList<Long>();
        final var thrown = catchThrowableOfType(type, () -> processTraceCall(request, restoredGas::add));
        assertThat(thrown).isNotNull();
        assertThat(restoredGas).containsExactly(refundableGas);
        return thrown;
    }

    /** A request at {@code latest} with one bundle per entry of {@code bundles}. */
    private static ActionTraceRequest traceRequest(final ActionTraceBundle... bundles) {
        final var request = new ActionTraceRequest();
        request.setBundles(List.of(bundles));
        return request;
    }

    /** Sends one tinybar from a funded contract to {@code recipient} and returns the trace of that transaction. */
    private ActionResponse traceTransferTo(final String recipient) {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var transaction = getContractCallRequest(contract.call_sendTo(recipient), contract);
        final var request = traceRequest(transaction);
        request.setStateOverrides(
                List.of(balanceOverride(Address.fromHexString(contract.getContractAddress()), 1_000_000L)));
        publishFixtureBlock();

        final var result = trace(request);

        assertThat(result).hasSize(1);
        final var root = result.getFirst();
        assertThat(root.getCalls()).hasSize(1);
        final var transfer = root.getCalls().getFirst();
        assertThat(transfer.getType()).isEqualTo(TypeEnum.CALL);
        assertThat(transfer.getFrom()).isEqualTo(root.getTo());
        assertThat(transfer.getTo()).isEqualToIgnoringCase(recipient);
        assertThat(transfer.getOutput()).isEqualTo("0x");
        return root;
    }

    /** An empty call from and to the zero address. */
    private static ContractCallRequest transaction() {
        final var transaction = new ContractCallRequest();
        transaction.setGas(TRANSACTION_GAS_LIMIT);
        return transaction;
    }

    private static EvmTransactionResult transactionResult(final ResponseCodeEnum status, final long gasUsed) {
        return new EvmTransactionResult(
                status, ContractFunctionResult.newBuilder().gasUsed(gasUsed).build());
    }

    private static String uint256Hex(final long value) {
        return Bytes32.leftPad(Bytes.ofUnsignedLong(value)).toHexString();
    }

    /** Runs in place of a transaction. It gets the context and the gas limit, and returns the gas it used. */
    private interface Execution extends ToLongBiFunction<ContractCallContext, Long> {}

    private record OverrideSnapshot(
            List<StateOverride> stateOverrides, @Nullable Object readValue, boolean writeLeaked) {

        private static final String LEAKED_KEY = "previous-trace";

        private static OverrideSnapshot capture(final ContractCallContext ctx) {
            final var overrides = ctx.getStateOverrides();
            return new OverrideSnapshot(
                    overrides == null ? List.of() : List.copyOf(overrides.values()),
                    ctx.getReadCacheState(1).get(LEAKED_KEY),
                    ctx.getWriteCacheState(1).containsKey(LEAKED_KEY));
        }
    }
}

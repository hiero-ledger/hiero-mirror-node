// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_EXECUTION_EXCEPTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.REVERT_REASON;
import static com.hedera.services.stream.proto.ContractActionType.SYSTEM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalToIgnoringCase;
import static org.hamcrest.Matchers.hasSize;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_RECORD_FILE_LATEST;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.TRANSACTION_GAS_LIMIT;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.stateOverride;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.node.app.records.BlockRecordService;
import jakarta.annotation.Resource;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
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
import org.hiero.mirror.web3.repository.RecordFileRepository;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.state.MirrorNodeState;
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
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc
class ContractDebugServiceTest extends AbstractContractCallServiceOpcodeTracerTest {

    private static final String ACTIONS_URI = "/api/v1/contracts/call/actions";
    private static final int NUM_DEPTHS = 4;
    private static final int ACTIONS_PER_DEPTH = 2;

    @MockitoBean
    private ContractActionRepository contractActionRepository;

    @Qualifier(CACHE_MANAGER_RECORD_FILE_LATEST)
    @Resource
    private CacheManager recordFileLatestCacheManager;

    @Resource
    private RecordFileRepository recordFileRepository;

    @Resource
    private MirrorNodeState mirrorNodeState;

    @Resource
    private MockMvc mockMvc;

    @Resource
    private Web3Properties web3Properties;

    private boolean actionsEnabled;
    private boolean blockOverridesEnabled;
    private boolean traceMultipleTransactions;

    @BeforeEach
    void setUp() {
        actionsEnabled = actionsApi().isEnabled();
        blockOverridesEnabled = web3Properties.isEnableBlockOverrides();
        traceMultipleTransactions = evmProperties.isTraceMultipleTransactions();
    }

    @AfterEach
    void tearDown() {
        actionsApi().setEnabled(actionsEnabled);
        web3Properties.setEnableBlockOverrides(blockOverridesEnabled);
        evmProperties.setTraceMultipleTransactions(traceMultipleTransactions);
    }

    @Test
    void actionsEndpointTracesEveryBundle() throws Exception {
        final var evmCodes = testWeb3jService.deploy(EvmCodes::deploy);
        final var ethCall = testWeb3jService.deploy(EthCall::deploy);
        final var recordFile = publishFixtureBlock();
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
                .andExpect(jsonPath("$.bundles[1].output").value(uint256Hex(recordFile.getIndex())))
                .andExpect(jsonPath("$.bundles[2].error").value("execution reverted"))
                .andExpect(jsonPath("$.bundles[2].revert_reason").value("Custom revert message"));
    }

    @Test
    void actionsEndpointReturnsTheActionsSoFarWhenTheTraceTimesOut() throws Exception {
        stubQueryTimeoutAfterTheFirstTransaction(action("0x01", TypeEnum.CALL));
        final var body = """
                {"bundles": [{"transactions": [{"to": "%1$s"}]}, {"transactions": [{"to": "%1$s"}]}]}
                """.formatted(Address.ZERO.toHexString());

        actionsCall(body)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.bundles", hasSize(1)))
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"));
    }

    @Test
    void actionsEndpointRejectsASenderThatDoesNotExist() throws Exception {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        publishFixtureBlock();
        final var body = """
                {"bundles": [{"transactions": [{"data": "%s", "from": "%s", "to": "%s"}]}]}
                """.formatted(
                        contract.call_getBlockNumber().encodeFunctionCall(),
                        toAddress(9_999_999L).toHexString(),
                        contract.getContractAddress());

        actionsCall(body)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString(PAYER_ACCOUNT_NOT_FOUND.name())))
                .andExpect(content().string(containsString("Sender account not found.")));
    }

    @Test
    void processTraceCallAppliesTheBlockOverrideOfEachBundle() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var recordFile = publishFixtureBlock();
        final long firstTime = 1_793_619_195L;
        final var first =
                BlockOverride.builder().blockNumber(80L).time(firstTime).build();
        final var second = BlockOverride.builder().blockNumber(90L).build();
        final var number = getContractCallRequest(contract.call_getBlockNumber(), contract);
        final var time = getContractCallRequest(contract.call_getBlockTimestamp(), contract);

        final var result = trace(
                traceRequest(bundle(first, number, time), bundle(second, number), bundle(BlockOverride.EMPTY, number)));

        assertThat(result)
                .hasSize(4)
                .allSatisfy(action -> assertThat(action.getError()).isNull());
        assertThat(result)
                .extracting(action -> decodedUint256(action.getOutput()))
                .containsExactly(
                        BigInteger.valueOf(80L),
                        BigInteger.valueOf(firstTime),
                        BigInteger.valueOf(90L),
                        BigInteger.valueOf(recordFile.getIndex()));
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
        assertThat(decodedUint256(result.get(4).getOutput())).isEqualTo(BigInteger.valueOf(recordFile.getIndex()));
    }

    @Test
    void processTraceCallKeepsTheTransactionIndexStateUnderABundleBlockOverride() {
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(15L)
                        .consensusStart(1_000L)
                        .consensusEnd(3_000L)
                        .count(2L))
                .persist();
        persistTransaction(1_000L);
        persistTransaction(2_000L);
        final var block = BlockType.of("15");
        final var override =
                BlockOverride.builder().blockNumber(80L).time(1_793_619_195L).build();
        final var timestamps = new ArrayList<Optional<Long>>();
        final var lastBlockNumbers = new ArrayList<Long>();
        doAnswer(invocation -> {
                    timestamps.add(ContractCallContext.get().getTimestamp());
                    final BlockInfo blockInfo = mirrorNodeState
                            .getReadableStates(BlockRecordService.NAME)
                            .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                            .get();
                    lastBlockNumbers.add(blockInfo.lastBlockNumber());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var request = traceRequest(bundle(override, transaction()), bundle(BlockOverride.EMPTY, transaction()));
        request.setBlock(block);
        request.setTransactionIndex(1);
        trace(request);

        // The override changes only the EVM block header. Both bundles read the state after the first transaction of
        // the block, and the bundle without an override sees the requested block again.
        assertThat(timestamps).containsExactly(Optional.of(1_001L), Optional.of(1_001L));
        assertThat(lastBlockNumbers).containsExactly(79L, 14L);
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

    @Test
    void processTraceCallReturnsAllActions() {
        // Given
        final var nestedAction = action("0x01", TypeEnum.CALL);
        final var topLevelAction = action("0x02", TypeEnum.CALL).addCallsItem(nestedAction);
        stubActions(topLevelAction);

        // When
        final var result = trace(traceRequest(transaction(), false));

        // Then
        assertThat(result).containsExactly(topLevelAction);
        assertThat(result.getFirst().getCalls()).containsExactly(nestedAction);
    }

    @Test
    void processTraceCallReturnsOnlyTopCall() {
        // Given
        final var topLevelAction = action("0x02", TypeEnum.STATICCALL);
        stubActions(topLevelAction);

        // When
        final var result = trace(traceRequest(transaction(), true));

        // Then
        assertThat(result).containsExactly(topLevelAction);
        assertThat(result.getFirst().getCalls()).isNullOrEmpty();
    }

    @Test
    void processTraceCallIntegrationReturnsActions() {
        // Given
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_multiplySimpleNumbers();
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        // When
        final var result = trace(traceRequest(transaction, false));

        // Then
        assertThat(result).isNotEmpty();
        assertThat(result.getFirst().getTo()).isEqualToIgnoringCase(contract.getContractAddress());
    }

    @Test
    void processTraceCallRecordsItsOwnCallTypeInTheMetrics() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var transaction = getContractCallRequest(contract.call_multiplySimpleNumbers(), contract);
        publishFixtureBlock();
        meterRegistry.clear(); // The contract deploy increases the gas limit metric

        trace(traceRequest(transaction, transaction));

        assertThat(meterRegistry
                        .find(ContractCallService.EVM_INVOCATION_METRIC)
                        .tag(ContractCallService.TAG_TYPE, "ETH_DEBUG_TRACE_CALL")
                        .counter())
                .isNotNull()
                .extracting(counter -> counter.count())
                .isEqualTo(2.0);
        assertThat(meterRegistry
                        .find(ContractCallService.GAS_LIMIT_METRIC)
                        .tag(ContractCallService.TAG_TYPE, "ETH_DEBUG_TRACE_CALL")
                        .counter())
                .isNotNull()
                .extracting(counter -> counter.count())
                .isEqualTo(2.0 * transaction.getGas());
        assertThat(meterRegistry
                        .find(ContractCallService.EVM_INVOCATION_METRIC)
                        .tag(ContractCallService.TAG_TYPE, "ETH_CALL")
                        .counter())
                .isNull();
    }

    @Test
    void processTraceCallReportsTheCallerAndTheCodeAddressOfADelegateCall() {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var implementation = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_delegateCallExternalFunction(implementation.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction, false));

        assertThat(result).hasSize(1);
        final var root = result.getFirst();
        assertThat(root.getCalls()).hasSize(1);
        final var delegateCall = root.getCalls().getFirst();
        assertThat(delegateCall.getType()).isEqualTo(TypeEnum.DELEGATECALL);
        assertThat(delegateCall.getFrom()).isEqualTo(root.getTo());
        assertThat(delegateCall.getTo()).isEqualToIgnoringCase(implementation.getContractAddress());
    }

    @Test
    void processTraceCallIntegrationOnlyTopCall() {
        // Given
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var functionCall = contract.call_callNonExisting(contract.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        // When
        final var allActions = trace(traceRequest(transaction, false));
        final var topCallOnly = trace(traceRequest(transaction, true));

        // Then
        assertThat(allActions).hasSize(1);
        assertThat(topCallOnly).hasSize(1);
        assertThat(allActions.getFirst().getCalls()).isNotEmpty();
        assertThat(topCallOnly.getFirst().getCalls()).isNullOrEmpty();
        assertThat(topCallOnly.getFirst().getTo())
                .isEqualTo(allActions.getFirst().getTo());
    }

    @Test
    void processTraceCallManyIntegrationOnlyTopCall() {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var functionCall = contract.call_callNonExisting(contract.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var allActions = trace(traceRequest(transaction, false));
        final var topCallsOnlyRequest = traceRequest(transaction, transaction, transaction);
        topCallsOnlyRequest.setOnlyTopCall(true);
        final var topCallsOnly = trace(topCallsOnlyRequest);

        assertThat(allActions).hasSize(1);
        assertThat(allActions.getFirst().getCalls()).isNotEmpty();
        assertThat(topCallsOnly).hasSize(3);
        assertThat(topCallsOnly).allSatisfy(action -> {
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

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().getError()).isNull();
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

        assertThat(result).hasSize(2);
        assertThat(result).allSatisfy(action -> assertThat(action.getError()).isNull());
        assertThat(decodedUint256(result.get(0).getOutput())).isEqualTo(BigInteger.valueOf(100L));
        assertThat(decodedUint256(result.get(1).getOutput())).isEqualTo(BigInteger.valueOf(200L));
    }

    @Test
    void processTraceCallReportsTheCallerAndTheTargetOfANestedCall() {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var target = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_callExternalFunction(target.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction, false));

        assertThat(result).hasSize(1);
        final var root = result.getFirst();
        assertThat(root.getTo()).isEqualToIgnoringCase(contract.getContractAddress());
        assertThat(root.getCalls()).hasSize(1);
        final var call = root.getCalls().getFirst();
        assertThat(call.getType()).isEqualTo(TypeEnum.CALL);
        assertThat(call.getFrom()).isEqualTo(root.getTo());
        assertThat(call.getTo()).isEqualToIgnoringCase(target.getContractAddress());
        assertThat(call.getGasUsed()).isNotNull();
    }

    @Test
    void processTraceCallRecordsANestedCreate2WithTheNewContractAddress() {
        final var contract = testWeb3jService.deploy(EthCall::deploy);
        final var transaction = getContractCallRequest(contract.call_deployViaCreate2(), contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction, false));

        assertThat(result).hasSize(1);
        final var root = result.getFirst();
        assertThat(root.getError()).isNull();
        assertThat(root.getCalls()).hasSize(1);
        final var creation = root.getCalls().getFirst();
        assertThat(creation.getType()).isEqualTo(TypeEnum.CREATE2);
        assertThat(creation.getError()).isNull();
        assertThat(creation.getFrom()).isEqualTo(root.getTo());
        assertThat(creation.getGasUsed()).isPositive();
        // The call returns the address of the contract it created, and the creation returns its runtime bytecode.
        assertThat(root.getOutput()).endsWithIgnoringCase(creation.getTo().substring(2));
        assertThat(creation.getOutput()).hasSizeGreaterThan(2);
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
        doAnswer(invocation -> {
                    final var actionContext = ContractCallContext.get().getActionContext();
                    for (int i = 0; i < ActionContext.MAX_ACTIONS; i++) {
                        actionContext.addAction(action("0x01", TypeEnum.CALL), 0, 0L);
                    }
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        final var restoredGas = new ArrayList<Long>();

        final var result = contractDebugService.processTraceCall(
                traceRequest(transaction(), transaction(), transaction()), restoredGas::add);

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
    void processTraceCallReportsTheTransactionGasOnTheRootAction() {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var target = testWeb3jService.deploy(EthCall::deploy);
        final var functionCall = contract.call_callExternalFunction(target.getContractAddress());
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();
        final var restoredGas = new ArrayList<Long>();

        final var result = contractDebugService.processTraceCall(traceRequest(transaction, false), restoredGas::add);

        // The root holds the gas limit and the gas charged for the transaction, intrinsic gas included. A nested
        // call holds the gas of its own frame.
        final var root = result.getFirst();
        assertThat(root.getGas()).isEqualTo(TRANSACTION_GAS_LIMIT);
        assertThat(root.getGasUsed()).isGreaterThan(21_000L).isLessThan(TRANSACTION_GAS_LIMIT);
        assertThat(restoredGas).containsExactly(TRANSACTION_GAS_LIMIT - root.getGasUsed());
        final var call = root.getCalls().getFirst();
        assertThat(call.getGas()).isLessThan(TRANSACTION_GAS_LIMIT);
        assertThat(call.getGasUsed()).isLessThan(root.getGasUsed());
    }

    @Test
    void processTraceCallRejectsMultipleTransactionsWithSharedWritableState() {
        final var restoredGas = new ArrayList<Long>();
        evmProperties.setSharedWritableState(true);
        try {
            final var request = traceRequest(transaction(), transaction());
            assertThatThrownBy(() -> contractDebugService.processTraceCall(request, restoredGas::add))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("sharedWritableState must be disabled");
        } finally {
            evmProperties.setSharedWritableState(false);
        }

        assertThat(restoredGas).containsExactly(2 * TRANSACTION_GAS_LIMIT);
        verify(transactionExecutionService, never()).execute(any(), anyLong());
    }

    @Test
    void processTraceCallRunsASingleTransactionWithSharedWritableState() {
        final var action = action("0x01", TypeEnum.CALL);
        stubActions(action);
        evmProperties.setSharedWritableState(true);
        try {
            assertThat(trace(traceRequest(transaction()))).containsExactly(action);
        } finally {
            evmProperties.setSharedWritableState(false);
        }
    }

    @Test
    void processTraceCallIncludesSha256Precompile() {
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var functionCall = contract.call_calculateSHA256();
        final var transaction = getContractCallRequest(functionCall, contract);
        publishFixtureBlock();

        final var result = trace(traceRequest(transaction, false));

        assertThat(result).isNotEmpty();
        assertThat(result.getFirst().getCalls())
                .extracting(ActionResponse::getTo)
                .anyMatch(to -> Address.SHA256.toHexString().equalsIgnoreCase(to));
    }

    @Test
    void processTraceCallManyReturnsOneActionPerRequest() {
        final var first = action("0x01", TypeEnum.CALL);
        final var second = action("0x02", TypeEnum.STATICCALL);
        final var remaining = new ArrayList<>(List.of(first, second));
        doAnswer(invocation -> {
                    final var ctx = ContractCallContext.get();
                    assertThat(ctx.getActionContext()).isNotNull();
                    ctx.getActionContext().addAction(remaining.removeFirst(), 0, 0L);
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var result = trace(traceRequest(transaction(), transaction()));

        assertThat(result).containsExactly(first, second);
        assertThat(remaining).isEmpty();
    }

    @Test
    void processTraceCallUsesNthTransactionInConsensusOrder() {
        final long first = 1_000L;
        final long second = 2_000L;
        final long third = 3_000L;
        final long fourth = 4_000L;
        final long fifth = 5_000L;
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(15L)
                        .consensusStart(first)
                        .consensusEnd(fifth)
                        .count(5L))
                .persist();
        persistTransaction(third);
        persistTransaction(fifth);
        persistTransaction(first);
        persistTransaction(fourth);
        persistTransaction(second);
        persistTransaction(first - 1);
        persistTransaction(fifth + 1);

        final var block = BlockType.of("15");
        // A positive index N reads state one nanosecond after the Nth EVM transaction.
        assertThat(executionTimestamp(block, 1)).contains(first + 1);
        assertThat(executionTimestamp(block, 2)).contains(second + 1);
        assertThat(executionTimestamp(block, 4)).contains(fourth + 1);
        assertThat(executionTimestamp(block, 5)).contains(fifth + 1);
        assertThat(executionTimestamp(block, -1)).contains(fifth);
        assertThat(executionTimestamp(block, 0)).contains(first - 1);

        assertThatThrownBy(() -> trace(traceCallAtIndex(block, 6)))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("transaction_index exceeds the number of transactions in the block");
    }

    @Test
    void processTraceCallReadsStateAfterTheChildRecordsOfTheNthTransaction() {
        final long first = 1_000L;
        final long second = 3_000L;
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(16L)
                        .consensusStart(first)
                        .consensusEnd(second)
                        .count(4L))
                .persist();
        persistTransaction(first);
        persistChildTransaction(first + 1, first);
        persistChildTransaction(first + 2, first);
        persistTransaction(second);

        final var block = BlockType.of("16");
        // Both child records of the first transaction are applied, not only the one at its timestamp plus one.
        assertThat(executionTimestamp(block, 1)).contains(first + 3);
        assertThat(executionTimestamp(block, 2)).contains(second + 1);
    }

    @Test
    void processTraceCallStartsAtBlockBoundaries() {
        final long consensusStart = 1_000L;
        final long firstTransaction = 2_500L;
        final long lastTransaction = 4_000L;
        final long consensusEnd = 9_000L;
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(22L)
                        .consensusStart(consensusStart)
                        .consensusEnd(consensusEnd)
                        .count(2L))
                .persist();
        persistTransaction(lastTransaction);
        persistTransaction(firstTransaction);
        persistTransaction(consensusStart - 1);
        persistTransaction(consensusEnd + 1);

        final var block = BlockType.of("22");
        assertThat(executionTimestamp(block, 0)).contains(consensusStart - 1);
        assertThat(executionTimestamp(block, 1)).contains(firstTransaction + 1);
        assertThat(executionTimestamp(block, 2)).contains(lastTransaction + 1);
        assertThat(executionTimestamp(block, -1)).contains(consensusEnd);

        assertThatThrownBy(() -> trace(traceCallAtIndex(block, 3)))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("transaction_index exceeds the number of transactions in the block");
    }

    @Test
    void processTraceCallHistoricalBlockWithoutIndexKeepsConsensusEnd() {
        final long consensusEnd = 9_000L;
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(21L)
                        .consensusStart(1_000L)
                        .consensusEnd(consensusEnd)
                        .count(1L))
                .persist();
        final var timestamps = new ArrayList<Optional<Long>>();
        doAnswer(invocation -> {
                    timestamps.add(ContractCallContext.get().getTimestamp());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var request = traceRequest(transaction(), transaction(), transaction());
        request.setBlock(BlockType.of("21"));
        trace(request);

        assertThat(timestamps)
                .containsExactly(Optional.of(consensusEnd), Optional.of(consensusEnd), Optional.of(consensusEnd));
    }

    @Test
    void processTraceCallRunsEveryTransactionInTheRequestBlock() {
        final var block = BlockType.of(Long.toString(persistRecordFile(40L).getIndex()));
        final var blocks = new ArrayList<BlockType>();
        doAnswer(invocation -> {
                    blocks.add(
                            ContractCallContext.get().getCallServiceParameters().getBlock());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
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

    @Test
    void processTraceCallReadsCurrentStateForSingleTransactionAtLatest() {
        final long consensusStart = genesisRecordFile.getConsensusEnd() + 1_000L;
        final long consensusEnd = consensusStart + 5_000L;
        domainBuilder
                .recordFile()
                .customize(
                        recordFile -> recordFile.consensusStart(consensusStart).consensusEnd(consensusEnd))
                .persist();
        persistTransaction(consensusStart + 1_000L);
        persistTransaction(consensusStart + 2_000L);
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();

        // Like eth_call, a single transaction at latest reads current state, so no timestamp is pinned.
        assertThat(executionTimestamp(BlockType.LATEST, -1)).isEmpty();
    }

    @Test
    void processTraceCallAppliesTransactionIndexToBlockNumberOfLatestRecordFile() {
        final long consensusStart = genesisRecordFile.getConsensusEnd() + 1_000L;
        final long secondTransaction = consensusStart + 2_000L;
        final var recordFile = domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(consensusStart).consensusEnd(consensusStart + 5_000L))
                .persist();
        persistTransaction(consensusStart + 1_000L);
        persistTransaction(secondTransaction);
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();

        assertThat(executionTimestamp(BlockType.of(recordFile.getIndex().toString()), 2))
                .contains(secondTransaction + 1);
    }

    @Test
    void processTraceCallRejectsTransactionIndexForUnknownBlock() {
        assertThatThrownBy(() -> trace(traceCallAtIndex(BlockType.of("999999"), 1)))
                .isInstanceOf(BlockNumberNotFoundException.class);
    }

    @Test
    void processTraceCallAcceptsTransactionIndexZero() {
        final var recordFile =
                domainBuilder.recordFile().customize(file -> file.count(0L)).persist();
        final long consensusStart = recordFile.getConsensusStart();
        final var timestamps = new ArrayList<Optional<Long>>();
        doAnswer(invocation -> {
                    timestamps.add(ContractCallContext.get().getTimestamp());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var request = traceRequest(transaction(), transaction(), transaction());
        request.setBlock(BlockType.of(Long.toString(recordFile.getIndex())));
        request.setTransactionIndex(0);
        trace(request);

        final long base = consensusStart - 1;
        assertThat(timestamps).containsExactly(Optional.of(base), Optional.of(base), Optional.of(base));
    }

    @Test
    void processTraceCallKeepsTransactionTimestampTheSame() {
        final long stateTimestamp = 1_700_000_000_000_000_000L;
        domainBuilder
                .recordFile()
                .customize(recordFile -> recordFile
                        .index(16L)
                        .consensusStart(stateTimestamp)
                        .consensusEnd(stateTimestamp + 1_000L)
                        .count(2L))
                .persist();
        persistTransaction(stateTimestamp);
        // transaction_index 2 selects this second transaction.
        persistTransaction(stateTimestamp + 1_000L);
        final var timestamps = new ArrayList<Optional<Long>>();
        doAnswer(invocation -> {
                    final var ctx = ContractCallContext.get();
                    final var timestamp = ctx.getTimestamp();
                    timestamps.add(timestamp);
                    assertThat(ctx.getTimestampForSystemFiles()).isEqualTo(timestamp.map(time -> time + 1));
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var request = traceRequest(
                transaction(),
                transaction(),
                transaction(),
                transaction(),
                transaction(),
                transaction(),
                transaction());
        request.setBlock(BlockType.of("16"));
        request.setTransactionIndex(2);
        trace(request);

        final var stateRead = Optional.of(stateTimestamp + 1_001L);
        assertThat(timestamps)
                .containsExactly(stateRead, stateRead, stateRead, stateRead, stateRead, stateRead, stateRead);
    }

    @Test
    void processTraceCallAtLatestReadsCurrentStateForEveryTransaction() {
        final var timestamps = new ArrayList<Optional<Long>>();
        doAnswer(invocation -> {
                    timestamps.add(ContractCallContext.get().getTimestamp());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        trace(traceRequest(transaction(), transaction(), transaction()));

        // Like eth_call and /simulate, a trace at latest pins no timestamp, so it stays on the current-state path.
        assertThat(timestamps).containsExactly(Optional.empty(), Optional.empty(), Optional.empty());
    }

    @Test
    void processTraceCallKeepsStateAcrossBundles() {
        final var stateOverride = stateOverride("00000000000000000000000000000000000004e4");
        final var recordFile = persistRecordFile(40L);
        final var snapshots = new ArrayList<OverrideSnapshot>();

        doAnswer(invocation -> {
                    final var ctx = ContractCallContext.get();
                    snapshots.add(OverrideSnapshot.capture(ctx));
                    if (snapshots.size() == 1) {
                        ctx.getReadCacheState(1).put("previous-trace", "read");
                        ctx.getWriteCacheState(1).put("previous-trace", "write");
                    }
                    ctx.getActionContext().addAction(action("0x0" + snapshots.size(), TypeEnum.CALL), 0, 0L);
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var request = traceRequest(transaction(), transaction(), transaction(), transaction());
        request.setBlock(BlockType.of(Long.toString(recordFile.getIndex())));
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
    void processTraceCallPropagatesLaterTransactionFailure() {
        final var first = action("0x01", TypeEnum.CALL);
        final var calls = new AtomicInteger();
        doAnswer(invocation -> {
                    if (calls.incrementAndGet() > 1) {
                        throw new MirrorEvmTransactionException(PAYER_ACCOUNT_NOT_FOUND, "sender not found", "0x");
                    }
                    ContractCallContext.get().getActionContext().addAction(first, 0, 0L);
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var thrown = catchThrowableOfType(
                MirrorEvmTransactionException.class, () -> trace(traceRequest(transaction(), transaction())));

        assertThat(thrown.getResponseCode()).isEqualTo(PAYER_ACCOUNT_NOT_FOUND);
        assertThat(thrown.getDetail()).isEqualTo("sender not found");
    }

    @Test
    void processTraceCallRefundsUnusedGasAndGasOfTransactionsThatDidNotRun() {
        final var first = action("0x01", TypeEnum.CALL);
        final var calls = new AtomicInteger();
        // Each transaction that runs uses a third of its gas. The second bundle's transaction fails, so the third
        // bundle never starts.
        doAnswer(invocation -> {
                    final long gasLimit = invocation.getArgument(1);
                    final var functionResult = ContractFunctionResult.newBuilder()
                            .gasUsed(gasLimit / 3)
                            .build();
                    if (calls.incrementAndGet() > 1) {
                        throw new MirrorEvmTransactionException(
                                PAYER_ACCOUNT_NOT_FOUND.name(),
                                "sender not found",
                                "0x",
                                new EvmTransactionResult(PAYER_ACCOUNT_NOT_FOUND, functionResult));
                    }
                    ContractCallContext.get().getActionContext().addAction(first, 0, 0L);
                    return new EvmTransactionResult(SUCCESS, functionResult);
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final var failed = transaction();
        failed.setGas(TRANSACTION_GAS_LIMIT / 2);
        final var skipped = transaction();
        skipped.setGas(TRANSACTION_GAS_LIMIT / 4);
        final var request = traceRequest(
                bundle(BlockOverride.EMPTY, transaction()),
                bundle(BlockOverride.EMPTY, failed),
                bundle(BlockOverride.EMPTY, skipped));

        final var restoredGas = new ArrayList<Long>();
        assertThatThrownBy(() -> contractDebugService.processTraceCall(request, restoredGas::add))
                .isInstanceOf(MirrorEvmTransactionException.class)
                .hasMessageContaining(PAYER_ACCOUNT_NOT_FOUND.name());

        assertThat(calls).hasValue(2);
        // The unused two thirds of each transaction that ran, plus the whole gas limit of the one that did not.
        assertThat(restoredGas)
                .containsExactly(
                        TRANSACTION_GAS_LIMIT * 2 / 3 + TRANSACTION_GAS_LIMIT / 2 * 2 / 3 + TRANSACTION_GAS_LIMIT / 4);
    }

    @Test
    void processTraceCallRefundsUnusedGasOfEveryTransaction() {
        // Each transaction uses a third of its gas.
        doAnswer(invocation -> {
                    final long gasLimit = invocation.getArgument(1);
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(gasLimit / 3)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        final var request = traceRequest(transaction(), transaction(), transaction());

        final var restoredGas = new ArrayList<Long>();
        contractDebugService.processTraceCall(request, restoredGas::add);

        assertThat(restoredGas).containsExactly(3 * TRANSACTION_GAS_LIMIT * 2 / 3);
    }

    @Test
    void processTraceCallRestoresAllGasWhenFailingBeforeExecution() {
        // An address that is not hex fails while the state overrides are read, before any transaction starts.
        final var request = traceRequest(transaction(), transaction());
        request.setStateOverrides(List.of(stateOverride("0xzz")));

        final var restoredGas = new ArrayList<Long>();
        assertThatThrownBy(() -> contractDebugService.processTraceCall(request, restoredGas::add))
                .isInstanceOf(NumberFormatException.class);

        assertThat(restoredGas).containsExactly(2 * TRANSACTION_GAS_LIMIT);
        verify(transactionExecutionService, never()).execute(any(), anyLong());
    }

    @Test
    void processTraceCallStopsAtTheDeadlineWithTheActionsSoFar() {
        final var first = action("0x01", TypeEnum.CALL);
        final var second = action("0x02", TypeEnum.CALL);
        final var calls = new AtomicInteger();
        // Each transaction uses a third of its gas. The tracer halts the second one at the deadline, and the executor
        // returns its result.
        doAnswer(invocation -> {
                    final var actionContext = ContractCallContext.get().getActionContext();
                    final long gasLimit = invocation.getArgument(1);
                    if (calls.incrementAndGet() == 1) {
                        actionContext.addAction(first, 0, gasLimit);
                    } else {
                        actionContext.addAction(second, 0, gasLimit);
                        actionContext.setTimedOut(true);
                    }
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(gasLimit / 3)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final long refundableGas = refundableGasAfterTimeout(threeTransactions(), first, second);

        assertThat(calls).hasValue(2);
        // The unused gas of the two transactions that ran, plus the whole gas limit of the one that did not.
        assertThat(refundableGas)
                .isEqualTo(2 * (TRANSACTION_GAS_LIMIT - TRANSACTION_GAS_LIMIT / 3) + TRANSACTION_GAS_LIMIT);
    }

    @Test
    void processTraceCallTurnsAFailureAfterTheDeadlineIntoATimeout() {
        final var first = action("0x01", TypeEnum.CALL);
        final var calls = new AtomicInteger();
        // The tracer halts the first transaction at the deadline, and the executor reports the halted frame as a
        // failure that used all of its gas.
        doAnswer(invocation -> {
                    calls.incrementAndGet();
                    final var actionContext = ContractCallContext.get().getActionContext();
                    final long gasLimit = invocation.getArgument(1);
                    actionContext.addAction(first, 0, gasLimit);
                    actionContext.setTimedOut(true);
                    throw new MirrorEvmTransactionException(
                            CONTRACT_EXECUTION_EXCEPTION.name(),
                            "TIMEOUT",
                            "0x",
                            new EvmTransactionResult(
                                    CONTRACT_EXECUTION_EXCEPTION,
                                    ContractFunctionResult.newBuilder()
                                            .gasUsed(gasLimit)
                                            .build()));
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());

        final long refundableGas = refundableGasAfterTimeout(threeTransactions(), first);

        assertThat(calls).hasValue(1);
        // A failure that used all of its gas refunds the configured percent of its gas limit, which is all of it here.
        assertThat(refundableGas).isEqualTo(3 * TRANSACTION_GAS_LIMIT);
    }

    @Test
    void processTraceCallTurnsAQueryTimeoutIntoATimeout() {
        final var first = action("0x01", TypeEnum.CALL);
        final var calls = stubQueryTimeoutAfterTheFirstTransaction(first);

        final long refundableGas = refundableGasAfterTimeout(threeTransactions(), first);

        assertThat(calls).hasValue(2);
        // The interrupted transaction has no result, so its whole gas limit is refundable like the one that did not
        // run.
        assertThat(refundableGas)
                .isEqualTo(TRANSACTION_GAS_LIMIT - TRANSACTION_GAS_LIMIT / 3 + 2 * TRANSACTION_GAS_LIMIT);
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

    private RecordFile persistRecordFile(final long index) {
        return domainBuilder
                .recordFile()
                .customize(file -> file.index(index)
                        .consensusStart(1_000L)
                        .consensusEnd(2_000L)
                        .count(0L))
                .persist();
    }

    private void persistTransaction(final long consensusTimestamp) {
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .nonce(0)
                        .parentConsensusTimestamp(null)
                        .type(CONTRACTCALL.getProtoId()))
                .persist();
    }

    /** Sends one tinybar from a funded contract to {@code recipient} and returns the trace of that transaction. */
    private ActionResponse traceTransferTo(final String recipient) {
        final var contract = testWeb3jService.deploy(InternalCaller::deploy);
        final var transaction = getContractCallRequest(contract.call_sendTo(recipient), contract);
        final var request = traceRequest(transaction, false);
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

    private void persistChildTransaction(final long consensusTimestamp, final long parentConsensusTimestamp) {
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .nonce(1)
                        .parentConsensusTimestamp(parentConsensusTimestamp)
                        .type(CONTRACTCALL.getProtoId()))
                .persist();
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

    private void stubActions(final ActionResponse... actions) {
        doAnswer(invocation -> {
                    final var ctx = ContractCallContext.get();
                    final var actionContext = ctx.getActionContext();
                    assertThat(actionContext).isNotNull();
                    for (final var action : actions) {
                        actionContext.addAction(action, 0, 0L);
                    }
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
    }

    /**
     * Runs {@code request}, which must time out with {@code expectedActions}, and returns the refundable gas it
     * restores.
     */
    private long refundableGasAfterTimeout(final ActionTraceRequest request, final ActionResponse... expectedActions) {
        final var restoredGas = new ArrayList<Long>();
        final var thrown = catchThrowableOfType(
                TraceTimeoutException.class, () -> contractDebugService.processTraceCall(request, restoredGas::add));
        assertThat(thrown).isNotNull();
        assertThat(thrown.getActionResponses()).containsExactly(expectedActions);
        assertThat(restoredGas).hasSize(1);
        return restoredGas.getFirst();
    }

    /**
     * The first transaction records {@code first} and uses a third of its gas. A database query of the next one passes
     * the deadline. Returns the count of executions.
     */
    private AtomicInteger stubQueryTimeoutAfterTheFirstTransaction(final ActionResponse first) {
        final var calls = new AtomicInteger();
        doAnswer(invocation -> {
                    final long gasLimit = invocation.getArgument(1);
                    if (calls.incrementAndGet() > 1) {
                        throw new QueryTimeoutException("Transaction timed out");
                    }
                    ContractCallContext.get().getActionContext().addAction(first, 0, gasLimit);
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(gasLimit / 3)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        return calls;
    }

    private static ActionTraceRequest threeTransactions() {
        return traceRequest(transaction(), transaction(), transaction());
    }

    /** An empty call from and to the zero address. */
    private static ContractCallRequest transaction() {
        final var transaction = new ContractCallRequest();
        transaction.setGas(TRANSACTION_GAS_LIMIT);
        return transaction;
    }

    private Optional<Long> executionTimestamp(final BlockType block, final int transactionIndex) {
        final var timestamps = new ArrayList<Optional<Long>>();
        doAnswer(invocation -> {
                    timestamps.add(ContractCallContext.get().getTimestamp());
                    return new EvmTransactionResult(
                            SUCCESS,
                            ContractFunctionResult.newBuilder()
                                    .gasUsed(TRANSACTION_GAS_LIMIT)
                                    .build());
                })
                .when(transactionExecutionService)
                .execute(any(), anyLong());
        trace(traceCallAtIndex(block, transactionIndex));
        assertThat(timestamps).hasSize(1);
        return timestamps.getFirst();
    }

    private static ActionTraceRequest traceCallAtIndex(final BlockType block, final int transactionIndex) {
        final var request = traceRequest(transaction());
        request.setBlock(block);
        request.setTransactionIndex(transactionIndex);
        return request;
    }

    private static StateOverride balanceOverride(final Address address, final long balance) {
        final var override = new StateOverride();
        override.setAddress(address.toHexString());
        override.setBalance(balance);
        return override;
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

    private static String uint256Hex(final long value) {
        return Bytes32.leftPad(Bytes.ofUnsignedLong(value)).toHexString();
    }

    private RecordFile publishFixtureBlock() {
        // Fixture deployments happen after the genesis record file. Publish a block containing that state.
        final var recordFile = domainBuilder.recordFile().persist();
        recordFileLatestCacheManager.getCache(CACHE_NAME_RECORD_FILE_LATEST).invalidate();
        return recordFile;
    }

    private static BigInteger decodedUint256(final String output) {
        return Bytes.fromHexString(output).toBigInteger();
    }

    private List<ActionResponse> trace(final ActionTraceRequest request) {
        return contractDebugService.processTraceCall(request, _ -> {});
    }

    private static ActionTraceBundle bundle(
            final BlockOverride blockOverride, final ContractCallRequest... transactions) {
        final var bundle = new ActionTraceBundle();
        bundle.setBlockOverride(blockOverride);
        bundle.setTransactions(List.of(transactions));
        return bundle;
    }

    /** A request at {@code latest} with one bundle per entry of {@code bundles}. */
    private static ActionTraceRequest traceRequest(final ActionTraceBundle... bundles) {
        final var request = new ActionTraceRequest();
        request.setBundles(List.of(bundles));
        return request;
    }

    /** A request at {@code latest} with one bundle that holds {@code transactions}. */
    private static ActionTraceRequest traceRequest(final ContractCallRequest... transactions) {
        return traceRequest(bundle(BlockOverride.EMPTY, transactions));
    }

    private static ActionTraceRequest traceRequest(final ContractCallRequest transaction, final boolean onlyTopCall) {
        final var request = traceRequest(transaction);
        request.setOnlyTopCall(onlyTopCall);
        return request;
    }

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

    private ActionResponse action(final String from, final TypeEnum type) {
        return new ActionResponse().from(from).to("0x03").type(type).gas(0L).gasUsed(0L);
    }
}

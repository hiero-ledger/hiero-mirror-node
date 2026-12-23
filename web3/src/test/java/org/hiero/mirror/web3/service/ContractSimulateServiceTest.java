// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.hedera.node.config.data.BlockStreamConfig;
import jakarta.annotation.Resource;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.SimulateCallError;
import org.hiero.mirror.rest.model.SimulateCallResult;
import org.hiero.mirror.rest.model.SimulateLog;
import org.hiero.mirror.rest.model.SimulateResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.CallServiceParameters;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.SimulateBlockStateCall;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.viewmodel.StorageEntry;
import org.hiero.mirror.web3.web3j.generated.Reverter;
import org.hiero.mirror.web3.web3j.generated.StorageContract;
import org.hiero.mirror.web3.web3j.generated.TestNestedAddressThis;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.generated.Uint256;

class ContractSimulateServiceTest extends AbstractContractCallServiceTest {

    private static final String CONSTRUCTOR_ONLY_INIT_CODE =
            "0x6080604052348015600f57600080fd5b5060a38061001c6000396000f3";
    // PUSH1 0 PUSH1 0 LOG0 STOP: the constructor emits one empty log, exposing the created contract's address.
    private static final String CONSTRUCTOR_LOGGING_INIT_CODE = "0x60006000a000";
    private static final String BLOCK_NUMBER_CONTRACT = "0x00000000000000000000000000000000000b0001";
    // NUMBER PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN: returns block.number.
    private static final String BLOCK_NUMBER_RUNTIME_CODE = "0x4360005260206000f3";
    private static final String FORWARDER = "0x00000000000000000000000000000000000b0002";
    private static final String FORWARDER_TO_REVERTER = "0x00000000000000000000000000000000000b0003";
    private static final String REVERTER = "0x00000000000000000000000000000000000b0004";
    private static final String SELF_DESTRUCTOR = "0x00000000000000000000000000000000000b0006";
    private static final String LOGGER = "0x00000000000000000000000000000000000b0007";
    private static final String TRANSFER_EMITTER = "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String STORE_OR_READ = "0x00000000000000000000000000000000000b0008";
    // 32 bytes of call data: SSTORE(0, data). Other call data: SSTORE(0, 0x63) then REVERT. None: return SLOAD(0).
    private static final String STORE_OR_REVERT_OR_READ_CODE =
            "0x368015601e576020146016576063600055600060" + "00fd5b600035600055005b60005460005260206000f3";
    // PUSH1 0 PUSH1 1 PUSH1 1 PUSH1 31 LOG2 STOP: logs one zero byte with topics 0x01 and 0x00.
    private static final String LOGGER_RUNTIME_CODE = "0x600060016001601fa200";
    // PUSH1 0 PUSH1 0 REVERT
    private static final String SELF_BALANCE_CONTRACT = "0x00000000000000000000000000000000000b0005";
    // SELFBALANCE PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN: returns the contract's own balance.
    private static final String SELF_BALANCE_RUNTIME_CODE = "0x4760005260206000f3";
    private static final String BLOCK_HASH_CONTRACT = "0x00000000000000000000000000000000000b000a";
    // Returns BLOCKHASH of the block number in the call data: CALLDATALOAD(0) BLOCKHASH MSTORE(0) RETURN(0, 32).
    private static final String BLOCK_HASH_RUNTIME_CODE = "0x6000354060005260206000f3";
    private static final String CALL_CODE_CALLER = "0x00000000000000000000000000000000000b000c";
    // CALLCODE(GAS, SELF_BALANCE_CONTRACT, 1, 0, 0, 0, 0) POP STOP: runs the other code in its own context.
    private static final String CALL_CODE_CALLER_RUNTIME_CODE =
            "0x60006000600060006001" + "7300000000000000000000000000000000000b0005" + "5af25000";
    private static final String SELF_CALLER = "0x00000000000000000000000000000000000b000b";
    // Unless called by itself: CALL(GAS, ADDRESS, 1, 0, 0, 0, 0) POP STOP, so it sends one tinybar to itself.
    private static final String SELF_CALLER_RUNTIME_CODE = "0x30331460155760006000600060006001305af150005b00";
    private static final String TIMESTAMP_CONTRACT = "0x00000000000000000000000000000000000b0009";
    // TIMESTAMP PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN: returns block.timestamp.
    private static final String TIMESTAMP_RUNTIME_CODE = "0x4260005260206000f3";
    private static final String REVERT_RUNTIME_CODE = "0x60006000fd";
    private static final String STORAGE_SLOT_0_KEY =
            "0x0000000000000000000000000000000000000000000000000000000000000000";

    @Resource
    private ContractSimulateService contractSimulateService;

    @MockitoSpyBean
    private TransactionExecutionService transactionExecutionService;

    @Resource
    private Web3Properties web3Properties;

    @Test
    void secondCallInSameEntrySeesFirstCallsStorageMutation() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var request = requestWithSingleEntry(setSlot0Call(contract, 42), getSlot0Call(contract));

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).getSuccess()).isTrue();
        assertThat(results.get(1).getSuccess()).isTrue();
        assertThat(decodeUint256(results.get(1).getReturnData())).isEqualTo(BigInteger.valueOf(42));
        assertThat(meterRegistry
                        .find(ContractCallService.EVM_INVOCATION_METRIC)
                        .tag(ContractCallService.TAG_TYPE, "ETH_SIMULATE")
                        .counter())
                .isNotNull()
                .extracting(counter -> counter.count())
                .isEqualTo(2.0);
        assertThat(meterRegistry
                        .find(ContractCallService.GAS_LIMIT_METRIC)
                        .tag(ContractCallService.TAG_TYPE, "ETH_SIMULATE")
                        .counter())
                .isNotNull()
                .extracting(counter -> counter.count())
                .isEqualTo(2 * 15_000_000.0);
    }

    @Test
    void stateOverrideAppliesOnceBeforeTheEntry() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var request =
                requestWithSingleEntry(getSlot0Call(contract), setSlot0Call(contract, 42), getSlot0Call(contract));
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(storageOverride(contract, 999)));

        final var results = simulate(request).getResult();

        assertThat(decodeUint256(results.get(0).getReturnData())).isEqualTo(BigInteger.valueOf(999));
        // The override is not applied again, so the third call sees the second call's write.
        assertThat(decodeUint256(results.get(2).getReturnData())).isEqualTo(BigInteger.valueOf(42));
    }

    @Test
    void laterEntrySeesEarlierOverridesAndWritesPlusItsOwnOverrides() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var first =
                entry(List.of(storageOverride(contract, 999)), getSlot0Call(contract), setSlot0Call(contract, 5));
        final var balanceOverride = codeOverride(SELF_BALANCE_CONTRACT, SELF_BALANCE_RUNTIME_CODE);
        balanceOverride.setBalance(1000L);
        final var second = entry(List.of(balanceOverride), getSlot0Call(contract), selfBalanceCall());
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(first, second));

        final var results = simulate(request).getResult();

        assertThat(decodeUint256(results.get(0).getReturnData())).isEqualTo(BigInteger.valueOf(999));
        assertThat(decodeUint256(results.get(2).getReturnData())).isEqualTo(BigInteger.valueOf(5));
        assertThat(decodeUint256(results.get(3).getReturnData())).isEqualTo(BigInteger.valueOf(1000));
    }

    @Test
    void laterOverrideKeepsTheUnreadFieldsOfAnEarlierOverride() {
        final var earlier = codeOverride(SELF_BALANCE_CONTRACT, SELF_BALANCE_RUNTIME_CODE);
        earlier.setBalance(1000L);
        final var storageOnly = new StateOverride();
        storageOnly.setAddress(SELF_BALANCE_CONTRACT);
        storageOnly.setStateDiff(List.of(storageEntry(7)));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(
                entry(
                        List.of(earlier, codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE)),
                        blockNumberCall()),
                entry(List.of(storageOnly), selfBalanceCall())));

        final var result = simulate(request).getResult().getLast();

        // The second entry does not override the code and balance, so the first entry's still apply.
        assertThat(decodeUint256(result.getReturnData())).isEqualTo(BigInteger.valueOf(1000));
    }

    @Test
    void laterOverrideKeepsTheUnreadSlotsOfAnEarlierOverride() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var balanceOnly = new StateOverride();
        balanceOnly.setAddress(contract.getContractAddress());
        balanceOnly.setBalance(1L);
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(
                entry(
                        List.of(
                                storageOverride(contract, 999),
                                codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE)),
                        blockNumberCall()),
                entry(List.of(balanceOnly), getSlot0Call(contract))));

        final var result = simulate(request).getResult().getLast();

        assertThat(decodeUint256(result.getReturnData())).isEqualTo(BigInteger.valueOf(999));
    }

    @Test
    void feePayingCallThenAnotherCallSucceeds() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var write = setSlot0Call(contract, 5);
        write.setFrom(getAliasAddressFromEntity(sender).toHexString());

        final var response = simulate(requestWithSingleEntry(write, getSlot0Call(contract)));

        final var results = response.getResult();
        assertThat(results).extracting(SimulateCallResult::getSuccess).containsExactly(true, true);
        assertThat(decodeUint256(results.get(1).getReturnData())).isEqualTo(BigInteger.valueOf(5));
    }

    @Test
    void revertedCallDoesNotAbortBatchOrLeakStateIntoNextCall() {
        final var storageContract = testWeb3jService.deploy(StorageContract::deploy);
        final var reverter = testWeb3jService.deploy(Reverter::deploy);

        final var setSlot0 = setSlot0Call(storageContract, 7);
        final var revertingCall = new ContractCallRequest();
        revertingCall.setTo(reverter.getContractAddress());
        revertingCall.setData(reverter.send_revertWithString().encodeFunctionCall());
        final var getSlot0 = getSlot0Call(storageContract);

        final var request = requestWithSingleEntry(setSlot0, revertingCall, getSlot0);

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(3);
        assertThat(results.get(0).getSuccess()).isTrue();
        assertThat(results.get(0).getError()).isEqualTo(new SimulateCallError());
        assertThat(results.get(1).getSuccess()).isFalse();
        assertThat(results.get(1).getLogs()).isEmpty();
        assertThat(results.get(1).getError().getCode()).isEqualTo(3);
        assertThat(results.get(1).getError().getMessage()).startsWith("execution reverted: ");
        assertThat(results.get(1).getError().getData()).isEqualTo(results.get(1).getReturnData());
        assertThat(results.get(2).getSuccess()).isTrue();
        assertThat(decodeUint256(results.get(2).getReturnData())).isEqualTo(BigInteger.valueOf(7));
    }

    @Test
    void twoContractCreatesInOneEntryGetDistinctAddresses() {
        final var request = requestWithSingleEntry(loggingCreateCall(), loggingCreateCall());

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).getSuccess()).isTrue();
        assertThat(results.get(1).getSuccess()).isTrue();
        assertThat(createdAddress(results.get(0))).isNotEqualTo(createdAddress(results.get(1)));
    }

    @Test
    void createWithChildContractThenAnotherCreateSucceeds() {
        final var nestedCreate = new ContractCallRequest();
        nestedCreate.setData(withHexPrefix(TestNestedAddressThis.BINARY));
        final var followUpCreate = new ContractCallRequest();
        followUpCreate.setData(CONSTRUCTOR_ONLY_INIT_CODE);

        final var request = requestWithSingleEntry(nestedCreate, followUpCreate);

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).getSuccess()).isTrue();
        assertThat(results.get(1).getSuccess()).isTrue();
    }

    @Test
    void entryIsTheBlockAfterTheAnchor() {
        final var request = requestWithSingleEntry(blockNumberCall(), timestampCall(), loggingCreateCall());
        request.getBlockStateCalls()
                .getFirst()
                .setStateOverrides(List.of(
                        codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE),
                        codeOverride(TIMESTAMP_CONTRACT, TIMESTAMP_RUNTIME_CODE)));

        final var results = simulate(request).getResult();

        final long anchorNumber = genesisRecordFile.getIndex();
        assertThat(decodeUint256(results.get(0).getReturnData())).isEqualTo(BigInteger.valueOf(anchorNumber + 1));
        assertThat(decodeUint256(results.get(1).getReturnData()))
                .isEqualTo(BigInteger.valueOf(anchorTime() + anchorInterval()));
        final var log = createdLog(results.get(2));
        assertThat(log.getBlockNumber()).isEqualTo(anchorNumber + 1);
        assertThat(log.getBlockHash())
                .hasSize(66)
                .isNotEqualTo("0x" + genesisRecordFile.getHash().substring(0, 64));
    }

    @Test
    void blockOverrideSetsTheEntrysBlockNumber() {
        final var request = requestWithSingleEntry(blockNumberCall(), loggingCreateCall());
        final var entry = request.getBlockStateCalls().getFirst();
        entry.setBlockOverride(BlockOverride.builder().blockNumber(256L).build());
        entry.setStateOverrides(List.of(codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE)));

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(decodeUint256(results.get(0).getReturnData())).isEqualTo(BigInteger.valueOf(256));
        final var log = createdLog(results.get(1));
        assertThat(log.getBlockNumber()).isEqualTo(256L);
        assertThat(log.getBlockHash())
                .hasSize(66)
                .isNotEqualTo("0x" + genesisRecordFile.getHash().substring(0, 64));
    }

    @Test
    void traceTransfersCapturesNestedTransfersAndDropsRevertedSubCalls() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var senderAddress = getAliasAddressFromEntity(sender).toHexString();
        final var receiverAddress =
                getAliasAddressFromEntity(accountEntityWithEvmAddressPersist()).toHexString();

        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(List.of(
                codeOverride(FORWARDER, forwardOneTinybarCode(receiverAddress)),
                codeOverride(REVERTER, REVERT_RUNTIME_CODE),
                codeOverride(FORWARDER_TO_REVERTER, forwardOneTinybarCode(REVERTER))));
        entry.setCalls(List.of(valueCall(senderAddress, FORWARDER), valueCall(senderAddress, FORWARDER_TO_REVERTER)));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(entry));
        request.setTraceTransfers(true);

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).extracting(SimulateCallResult::getSuccess).containsExactly(true, true);
        // Parent transfer first, then the sub-call's transfer to an account without code.
        assertThat(results.get(0).getLogs())
                .extracting(ContractSimulateServiceTest::describeTransfer)
                .containsExactly(transfer(senderAddress, FORWARDER, 2), transfer(FORWARDER, receiverAddress, 1));
        // Transfer amounts are 32-byte words.
        assertThat(results.get(0).getLogs()).allMatch(log -> log.getData().length() == 66);
        // The reverted sub-call's transfer never happened, so only the parent's remains.
        assertThat(results.get(1).getLogs())
                .extracting(ContractSimulateServiceTest::describeTransfer)
                .containsExactly(transfer(senderAddress, FORWARDER_TO_REVERTER, 2));
    }

    @Test
    void transactionAndLogIndicesCountAcrossTheEntry() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var receiver = accountEntityWithEvmAddressPersist();

        final var request = requestWithSingleEntry(transferCall(sender, receiver), transferCall(sender, receiver));
        request.setTraceTransfers(true);

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(2);
        final var firstLog = results.get(0).getLogs().getFirst();
        final var secondLog = results.get(1).getLogs().getFirst();
        assertThat(firstLog.getTransactionIndex()).isZero();
        assertThat(firstLog.getIndex()).isZero();
        assertThat(secondLog.getTransactionIndex()).isEqualTo(1L);
        assertThat(secondLog.getIndex()).isEqualTo(1L);
        assertThat(secondLog.getBlockNumber()).isEqualTo(firstLog.getBlockNumber());
        assertThat(secondLog.getTransactionHash()).isNotEqualTo(firstLog.getTransactionHash());
    }

    @Test
    void traceTransfersCapturesTransferToItself() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var senderAddress = getAliasAddressFromEntity(sender).toHexString();
        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(List.of(codeOverride(SELF_CALLER, SELF_CALLER_RUNTIME_CODE)));
        entry.setCalls(List.of(valueCall(senderAddress, SELF_CALLER)));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(entry));
        request.setTraceTransfers(true);

        final var result = simulate(request).getResult().getFirst();

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getLogs())
                .extracting(ContractSimulateServiceTest::describeTransfer)
                .containsExactly(transfer(senderAddress, SELF_CALLER, 2), transfer(SELF_CALLER, SELF_CALLER, 1));
    }

    @Test
    void traceTransfersSkipsCallCode() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var senderAddress = getAliasAddressFromEntity(sender).toHexString();
        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(List.of(
                codeOverride(CALL_CODE_CALLER, CALL_CODE_CALLER_RUNTIME_CODE),
                codeOverride(SELF_BALANCE_CONTRACT, SELF_BALANCE_RUNTIME_CODE)));
        entry.setCalls(List.of(valueCall(senderAddress, CALL_CODE_CALLER)));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(entry));
        request.setTraceTransfers(true);

        final var result = simulate(request).getResult().getFirst();

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getLogs())
                .extracting(ContractSimulateServiceTest::describeTransfer)
                .containsExactly(transfer(senderAddress, CALL_CODE_CALLER, 2));
    }

    @Test
    void traceTransfersCapturesSelfDestructBeneficiaryTransfer() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var beneficiaryAddress =
                getAliasAddressFromEntity(accountEntityWithEvmAddressPersist()).toHexString();
        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(
                List.of(codeOverride(SELF_DESTRUCTOR, "0x73" + beneficiaryAddress.substring(2) + "ff")));
        final var call = new ContractCallRequest();
        call.setFrom(getAliasAddressFromEntity(sender).toHexString());
        call.setTo(SELF_DESTRUCTOR);
        entry.setCalls(List.of(call));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(entry));
        request.setTraceTransfers(true);

        final var result = simulate(request).getResult().getFirst();

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getLogs())
                .extracting(ContractSimulateServiceTest::describeTransfer)
                .containsExactly(transfer(SELF_DESTRUCTOR, beneficiaryAddress, 100_000_000));
    }

    @Test
    void traceTransfersKeepsSelfDestructWithEmptyStackAnOrdinaryHalt() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(List.of(codeOverride(SELF_DESTRUCTOR, "0xff")));
        final var call = new ContractCallRequest();
        call.setFrom(getAliasAddressFromEntity(sender).toHexString());
        call.setTo(SELF_DESTRUCTOR);
        entry.setCalls(List.of(call));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(entry));
        request.setTraceTransfers(true);

        final var result = simulate(request).getResult().getFirst();

        assertThat(result.getSuccess()).isFalse();
        assertThat(result.getError().getMessage()).isEqualTo("CONTRACT_EXECUTION_EXCEPTION");
        assertThat(result.getLogs()).isEmpty();
    }

    @Test
    void revertedCallChangesAreNotSeenByLaterCalls() {
        final var request = requestWithSingleEntry(
                storeCall("0x" + "%064x".formatted(7)), storeCall(null), storeCall("0x01"), storeCall(null));
        request.getBlockStateCalls()
                .getFirst()
                .setStateOverrides(List.of(codeOverride(STORE_OR_READ, STORE_OR_REVERT_OR_READ_CODE)));

        final var results = simulate(request).getResult();

        // All calls use the same contract and slot.
        assertThat(results).extracting(SimulateCallResult::getSuccess).containsExactly(true, true, false, true);
        // The second call sees the first call's write.
        assertThat(decodeUint256(results.get(1).getReturnData())).isEqualTo(BigInteger.valueOf(7));
        assertThat(results.get(2).getError().getCode()).isEqualTo(3);
        // The fourth call sees the first call's write, not the reverted call's.
        assertThat(decodeUint256(results.get(3).getReturnData())).isEqualTo(BigInteger.valueOf(7));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0xabcabcabcabcabcabcabcabcabcabcabcabcabca", "0x00000000000000000000000000000000000c0f0f"})
    void missingAccountGetsTheOverrideOfALaterEntry(final String address) {
        final var call = new ContractCallRequest();
        call.setTo(address);
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(
                entry(List.of(), call), entry(List.of(codeOverride(address, BLOCK_NUMBER_RUNTIME_CODE)), call)));

        final var results = simulate(request).getResult();

        // The first call finds no account. The second one runs the overridden code.
        assertThat(results.get(0).getReturnData()).isEqualTo(HEX_PREFIX);
        assertThat(decodeUint256(results.get(1).getReturnData()))
                .isEqualTo(BigInteger.valueOf(genesisRecordFile.getIndex() + 2));
    }

    @Test
    void revertedCallHasNoTransferLogs() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var request = requestWithSingleEntry(
                valueCall(getAliasAddressFromEntity(sender).toHexString(), REVERTER));
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(codeOverride(REVERTER, REVERT_RUNTIME_CODE)));
        request.setTraceTransfers(true);

        final var result = simulate(request).getResult().getFirst();

        assertThat(result.getSuccess()).isFalse();
        assertThat(result.getLogs()).isEmpty();
    }

    @Test
    void logsKeepTheOrderTheyWereEmittedIn() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var senderAddress = getAliasAddressFromEntity(sender).toHexString();
        final var receiverAddress =
                getAliasAddressFromEntity(accountEntityWithEvmAddressPersist()).toHexString();
        // LOG0, CALL(value = 1) to the receiver, LOG0.
        final var code = "0x60006000a0" + forwardOneTinybarCode(receiverAddress).substring(2, 68) + "60006000a000";
        final var request = requestWithSingleEntry(valueCall(senderAddress, LOGGER));
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(codeOverride(LOGGER, code)));
        request.setTraceTransfers(true);

        final var logs = simulate(request).getResult().getFirst().getLogs();

        assertThat(logs)
                .extracting(ContractSimulateServiceTest::describeLog)
                .containsExactly(
                        transfer(senderAddress, LOGGER, 2),
                        "log by " + lastAddressBytes(LOGGER),
                        transfer(LOGGER, receiverAddress, 1),
                        "log by " + lastAddressBytes(LOGGER));
        assertThat(logs).extracting(SimulateLog::getIndex).containsExactly(0L, 1L, 2L, 3L);
    }

    @Test
    void laterEntryBuildsOnEarlierEntrysState() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var request = requestWithEntries(List.of(setSlot0Call(contract, 42)), List.of(getSlot0Call(contract)));

        final var response = simulate(request);

        assertThat(response.getResult()).hasSize(2);
        assertThat(response.getResult().get(0).getSuccess()).isTrue();
        assertThat(decodeUint256(response.getResult().get(1).getReturnData())).isEqualTo(BigInteger.valueOf(42));
    }

    @Test
    void stateOverridePersistsIntoLaterEntries() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);

        final var overriddenEntry = new SimulateBlockStateCall();
        overriddenEntry.setCalls(List.of(getSlot0Call(contract)));
        overriddenEntry.setStateOverrides(List.of(storageOverride(contract, 999)));

        final var plainEntry = new SimulateBlockStateCall();
        plainEntry.setCalls(List.of(getSlot0Call(contract)));

        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(overriddenEntry, plainEntry));

        final var response = simulate(request);

        assertThat(response.getResult()).hasSize(2);
        assertThat(decodeUint256(response.getResult().get(0).getReturnData())).isEqualTo(BigInteger.valueOf(999));
        assertThat(decodeUint256(response.getResult().get(1).getReturnData())).isEqualTo(BigInteger.valueOf(999));
    }

    @Test
    void laterEntryStorageOverrideReplacesEarlierEntrysWrite() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var stateDiffOverride = new StateOverride();
        stateDiffOverride.setAddress(contract.getContractAddress());
        stateDiffOverride.setStateDiff(List.of(storageEntry(7)));

        final var writingEntry = new SimulateBlockStateCall();
        writingEntry.setCalls(List.of(setSlot0Call(contract, 42)));
        final var overridingEntry = new SimulateBlockStateCall();
        overridingEntry.setStateOverrides(List.of(stateDiffOverride));
        overridingEntry.setCalls(List.of(getSlot0Call(contract)));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(writingEntry, overridingEntry));

        final var response = simulate(request);

        assertThat(decodeUint256(response.getResult().get(1).getReturnData())).isEqualTo(BigInteger.valueOf(7));
    }

    @Test
    void laterEntryBalanceOverrideReplacesEarlierEntrysTransfer() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var receivingEntry = new SimulateBlockStateCall();
        receivingEntry.setStateOverrides(List.of(codeOverride(SELF_BALANCE_CONTRACT, SELF_BALANCE_RUNTIME_CODE)));
        receivingEntry.setCalls(
                List.of(valueCall(getAliasAddressFromEntity(sender).toHexString(), SELF_BALANCE_CONTRACT)));
        final var balanceOverride = codeOverride(SELF_BALANCE_CONTRACT, SELF_BALANCE_RUNTIME_CODE);
        balanceOverride.setBalance(1000L);
        final var overridingEntry = new SimulateBlockStateCall();
        overridingEntry.setStateOverrides(List.of(balanceOverride));
        final var balanceCall = new ContractCallRequest();
        balanceCall.setTo(SELF_BALANCE_CONTRACT);
        overridingEntry.setCalls(List.of(balanceCall));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(receivingEntry, overridingEntry));

        final var response = simulate(request);

        assertThat(response.getResult().get(1).getSuccess()).isTrue();
        assertThat(decodeUint256(response.getResult().get(1).getReturnData())).isEqualTo(BigInteger.valueOf(1000));
    }

    @Test
    void createsInSeparateEntriesGetDistinctAddresses() {
        final var request = requestWithEntries(List.of(loggingCreateCall()), List.of(loggingCreateCall()));

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).getSuccess()).isTrue();
        assertThat(results.get(1).getSuccess()).isTrue();
        assertThat(createdAddress(results.get(0))).isNotEqualTo(createdAddress(results.get(1)));
    }

    @Test
    void eachEntryRunsAndIsReportedAsItsOwnBlockAfterTheAnchor() {
        final var firstEntry = new SimulateBlockStateCall();
        firstEntry.setStateOverrides(List.of(codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE)));
        firstEntry.setCalls(List.of(blockNumberCall(), loggingCreateCall()));
        final var secondEntry = new SimulateBlockStateCall();
        secondEntry.setCalls(List.of(blockNumberCall(), loggingCreateCall()));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(firstEntry, secondEntry));

        final var results = simulate(request).getResult();

        assertThat(results).hasSize(4);
        final long anchorNumber = genesisRecordFile.getIndex();
        assertThat(decodeUint256(results.get(0).getReturnData())).isEqualTo(BigInteger.valueOf(anchorNumber + 1));
        assertThat(decodeUint256(results.get(2).getReturnData())).isEqualTo(BigInteger.valueOf(anchorNumber + 2));
        final var firstEntryLog = createdLog(results.get(1));
        final var secondEntryLog = createdLog(results.get(3));
        assertThat(firstEntryLog.getBlockNumber()).isEqualTo(anchorNumber + 1);
        assertThat(secondEntryLog.getBlockNumber()).isEqualTo(anchorNumber + 2);
        assertThat(secondEntryLog.getBlockHash()).hasSize(66).isNotEqualTo(firstEntryLog.getBlockHash());
    }

    @Test
    void transactionAndLogIndicesRestartPerEntry() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var receiver = accountEntityWithEvmAddressPersist();

        final var request = requestWithEntries(
                List.of(transferCall(sender, receiver), transferCall(sender, receiver)),
                List.of(transferCall(sender, receiver)));
        request.setTraceTransfers(true);

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(3);

        final var firstEntryFirstLog = results.get(0).getLogs().getFirst();
        final var firstEntrySecondLog = results.get(1).getLogs().getFirst();
        final var secondEntryLog = results.get(2).getLogs().getFirst();

        assertThat(firstEntryFirstLog.getTransactionIndex()).isZero();
        assertThat(firstEntryFirstLog.getIndex()).isZero();
        assertThat(firstEntrySecondLog.getTransactionIndex()).isEqualTo(1L);
        assertThat(firstEntrySecondLog.getIndex()).isEqualTo(1L);
        assertThat(secondEntryLog.getTransactionIndex()).isZero();
        assertThat(secondEntryLog.getIndex()).isZero();
        assertThat(secondEntryLog.getBlockNumber()).isEqualTo(firstEntryFirstLog.getBlockNumber() + 1);
        assertThat(secondEntryLog.getTransactionHash()).isNotEqualTo(firstEntryFirstLog.getTransactionHash());
    }

    @Test
    void laterEntriesContinueTheBlockNumberAndTime() {
        final long time = anchorTime() + 100;
        final var first = new SimulateBlockStateCall();
        first.setBlockOverride(
                BlockOverride.builder().blockNumber(200L).time(time).build());
        first.setStateOverrides(List.of(
                codeOverride(BLOCK_NUMBER_CONTRACT, BLOCK_NUMBER_RUNTIME_CODE),
                codeOverride(TIMESTAMP_CONTRACT, TIMESTAMP_RUNTIME_CODE)));
        first.setCalls(List.of(blockNumberCall(), timestampCall()));
        final var second = new SimulateBlockStateCall();
        second.setCalls(List.of(blockNumberCall(), timestampCall()));
        final var third = new SimulateBlockStateCall();
        third.setBlockOverride(BlockOverride.builder().time(time + 1000).build());
        third.setCalls(List.of(blockNumberCall(), timestampCall()));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(first, second, third));

        final var results = simulate(request).getResult();

        assertThat(results)
                .extracting(result -> decodeUint256(result.getReturnData()).longValue())
                .containsExactly(200L, time, 201L, time + anchorInterval(), 202L, time + 1000);
    }

    @Test
    void blockTimeFollowsTheBlockNumberGap() {
        final long time = anchorTime() + 100;
        final var first = new SimulateBlockStateCall();
        first.setBlockOverride(
                BlockOverride.builder().blockNumber(10L).time(time).build());
        first.setStateOverrides(List.of(codeOverride(TIMESTAMP_CONTRACT, TIMESTAMP_RUNTIME_CODE)));
        first.setCalls(List.of(timestampCall()));
        final var second = new SimulateBlockStateCall();
        second.setBlockOverride(BlockOverride.builder().blockNumber(40L).build());
        second.setCalls(List.of(timestampCall()));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(first, second));

        final var results = simulate(request).getResult();

        // Block 40 is 30 blocks after block 10, so it is 30 block periods later.
        assertThat(decodeUint256(results.getLast().getReturnData()).longValue())
                .isEqualTo(time + 30 * anchorInterval());
    }

    @ParameterizedTest
    @CsvSource({"earliest, 12", "latest, 5"})
    void blockTimeUsesTheBlockPeriodOfTheSelectedBlock(final String block, final long period) {
        final long firstBlock = genesisRecordFile.getIndex();
        final var latest = domainBuilder
                .recordFile()
                .customize(r -> r.index(firstBlock + 100L))
                .persist();
        final var selected = "latest".equals(block) ? latest : genesisRecordFile;
        final var first = new SimulateBlockStateCall();
        first.setStateOverrides(List.of(codeOverride(TIMESTAMP_CONTRACT, TIMESTAMP_RUNTIME_CODE)));
        first.setCalls(List.of(timestampCall()));
        final var second = new SimulateBlockStateCall();
        second.setCalls(List.of(timestampCall()));
        final var request = new SimulateRequest();
        request.setBlock(BlockType.of(block));
        request.setBlockStateCalls(List.of(first, second));

        final var blockPeriods = evmProperties.getBlockPeriods();
        evmProperties.setBlockPeriods(
                new TreeMap<>(Map.of(firstBlock, Duration.ofSeconds(12L), firstBlock + 100L, Duration.ofSeconds(5L))));
        try {
            final long time = selected.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
            assertThat(simulate(request).getResult())
                    .extracting(result -> decodeUint256(result.getReturnData()).longValue())
                    .containsExactly(time + period, time + 2 * period);
        } finally {
            evmProperties.setBlockPeriods(blockPeriods);
        }
    }

    @ParameterizedTest
    @CsvSource({"20,10,19,", "20,10,20,", "20,10,,10", "20,10,,9"})
    void laterBlockOverrideMustIncrease(
            final long firstNumber, final long firstTime, final Long laterNumber, final Long laterTime) {
        final long anchorTime = anchorTime();
        final var first = new SimulateBlockStateCall();
        first.setBlockOverride(BlockOverride.builder()
                .blockNumber(firstNumber)
                .time(anchorTime + firstTime)
                .build());
        first.setCalls(List.of(blockNumberCall()));
        final var later = new SimulateBlockStateCall();
        later.setBlockOverride(BlockOverride.builder()
                .blockNumber(laterNumber)
                .time(laterTime != null ? anchorTime + laterTime : null)
                .build());
        later.setCalls(List.of(blockNumberCall()));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(first, later));

        assertThat(refundableGasAfterFailure(request, InvalidParametersException.class))
                .isEqualTo(totalGas(request));
    }

    @Test
    void laterBlockOverrideBelowTheAnchorIsRejected() {
        final var later = new SimulateBlockStateCall();
        later.setBlockOverride(BlockOverride.builder()
                .blockNumber(genesisRecordFile.getIndex())
                .build());
        later.setCalls(List.of(blockNumberCall()));
        final var request = requestWithSingleEntry(blockNumberCall());
        request.setBlockStateCalls(List.of(request.getBlockStateCalls().getFirst(), later));

        assertThat(refundableGasAfterFailure(request, InvalidParametersException.class))
                .isEqualTo(totalGas(request));
    }

    @Test
    void successfulCallHasAnEmptyError() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);

        final var result = simulate(requestWithSingleEntry(getSlot0Call(contract)))
                .getResult()
                .getFirst();

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getError()).isEqualTo(new SimulateCallError());
    }

    @Test
    void blockHashOfSimulatedBlocksMatchesTheirLogs() {
        final long anchorNumber = genesisRecordFile.getIndex();
        final var first = new SimulateBlockStateCall();
        first.setStateOverrides(List.of(
                codeOverride(BLOCK_HASH_CONTRACT, BLOCK_HASH_RUNTIME_CODE), codeOverride(LOGGER, LOGGER_RUNTIME_CODE)));
        first.setCalls(List.of(loggerCall()));
        final var second = new SimulateBlockStateCall();
        // Block anchor + 10 skips the numbers between it and the first block.
        second.setBlockOverride(
                BlockOverride.builder().blockNumber(anchorNumber + 10).build());
        second.setCalls(List.of(
                blockHashCall(anchorNumber + 1),
                blockHashCall(anchorNumber + 5),
                blockHashCall(anchorNumber + 10),
                loggerCall()));
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(first, second));

        final var results = simulate(request).getResult();

        final var firstBlockHash = results.get(0).getLogs().getFirst().getBlockHash();
        final var secondBlockHash = results.get(4).getLogs().getFirst().getBlockHash();
        assertThat(results.get(1).getReturnData()).isEqualTo(firstBlockHash);
        // A skipped block number has a hash too.
        assertThat(results.get(2).getReturnData())
                .hasSize(66)
                .isNotEqualTo(HEX_PREFIX + "0".repeat(64))
                .isNotIn(firstBlockHash, secondBlockHash);
        assertThat(results.get(3).getReturnData()).isEqualTo(secondBlockHash);
    }

    @Test
    void contractLogTopicsAreFullWords() {
        final var call = new ContractCallRequest();
        call.setTo(LOGGER);
        final var request = requestWithSingleEntry(call);
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(codeOverride(LOGGER, LOGGER_RUNTIME_CODE)));

        final var log = simulate(request).getResult().getFirst().getLogs().getFirst();

        assertThat(log.getTopics())
                .containsExactly(
                        "0x0000000000000000000000000000000000000000000000000000000000000001",
                        "0x0000000000000000000000000000000000000000000000000000000000000000");
        assertThat(log.getData()).isEqualTo("0x00");
    }

    @Test
    void transferLogPrecedesContractLogsOfTheSameCall() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var senderAddress = getAliasAddressFromEntity(sender).toHexString();
        final var request = requestWithSingleEntry(valueCall(senderAddress, LOGGER), valueCall(senderAddress, LOGGER));
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(codeOverride(LOGGER, LOGGER_RUNTIME_CODE)));
        request.setTraceTransfers(true);

        final var results = simulate(request).getResult();

        final var firstLogs = results.get(0).getLogs();
        final var secondLogs = results.get(1).getLogs();
        assertThat(firstLogs).extracting(SimulateLog::getAddress).containsExactly(TRANSFER_EMITTER, LOGGER);
        assertThat(firstLogs).extracting(SimulateLog::getIndex).containsExactly(0L, 1L);
        assertThat(secondLogs).extracting(SimulateLog::getIndex).containsExactly(2L, 3L);
        assertThat(firstLogs).extracting(SimulateLog::getTransactionIndex).containsOnly(0L);
        assertThat(secondLogs).extracting(SimulateLog::getTransactionIndex).containsOnly(1L);
        assertThat(firstLogs.get(0).getTransactionHash())
                .isEqualTo(firstLogs.get(1).getTransactionHash());
        assertThat(secondLogs.get(0).getTransactionHash())
                .isNotEqualTo(firstLogs.get(0).getTransactionHash());
    }

    @Test
    void traceTransfersDisabledProducesNoTransferLog() {
        final var sender = accountEntityPersistCustomizable(e -> e.balance(DEFAULT_ACCOUNT_BALANCE));
        final var receiver = accountEntityWithEvmAddressPersist();

        final var request = requestWithSingleEntry(transferCall(sender, receiver));

        final var response = simulate(request);

        final var results = response.getResult();
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().getLogs()).isEmpty();
    }

    @Test
    void successfulCallsKeepTheirUnusedGasRefundable() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var firstCall = getSlot0Call(contract);
        firstCall.setGas(1_000_000L);
        final var secondCall = getSlot0Call(contract);
        secondCall.setGas(2_000_000L);
        final var request = requestWithSingleEntry(firstCall, secondCall);

        final var restoredGas = new AtomicLong(-1L);

        final var results = contractSimulateService
                .simulate(request, totalGas(request), restoredGas::set)
                .getResult();

        final var gasUsed = results.getFirst().getGasUsed() + results.getLast().getGasUsed();
        assertThat(restoredGas).hasValue(3_000_000L - gasUsed);
    }

    @Test
    void unknownBlockFailsRequestAndKeepsAllGasRefundable() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var firstCall = getSlot0Call(contract);
        firstCall.setGas(2_000_000L);
        final var secondCall = getSlot0Call(contract);
        secondCall.setGas(3_000_000L);
        final var request = requestWithSingleEntry(firstCall, secondCall);
        request.setBlock(BlockType.of("0x7ffffff0"));

        assertThat(refundableGasAfterFailure(request, BlockNumberNotFoundException.class))
                .isEqualTo(5_000_000L);
    }

    @Test
    void exceededRequestTimeoutFailsRequestAndKeepsUnattemptedGasRefundable() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var call = getSlot0Call(contract);
        call.setGas(2_000_000L);
        final var request = requestWithSingleEntry(call);
        final var responseProperties = web3Properties.getApi().get(SIMULATE).getResponse();
        final var timeout = responseProperties.getTimeout();
        responseProperties.setTimeout(Duration.ZERO);

        try {
            assertThat(refundableGasAfterFailure(request, QueryTimeoutException.class))
                    .isEqualTo(2_000_000L);
        } finally {
            responseProperties.setTimeout(timeout);
        }
    }

    @Test
    void unexpectedExecutorFailureFailsRequestAndKeepsUnusedGasRefundable() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var firstCall = setSlot0Call(contract, 42);
        firstCall.setGas(2_000_000L);
        final var secondCall = getSlot0Call(contract);
        secondCall.setGas(3_000_123L);
        final var request = requestWithSingleEntry(firstCall, secondCall);

        doThrow(new RuntimeException("unexpected"))
                .when(transactionExecutionService)
                .execute(any(CallServiceParameters.class), anyLong());

        // The failed call used none of its gas.
        assertThat(refundableGasAfterFailure(request, RuntimeException.class)).isEqualTo(5_000_123L);
    }

    @Test
    void internalErrorFailsTheWholeRequest() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var firstCall = getSlot0Call(contract);
        firstCall.setGas(2_000_000L);
        final var secondCall = getSlot0Call(contract);
        secondCall.setGas(3_000_000L);
        final var request = requestWithSingleEntry(firstCall, secondCall);

        // The executor fails with FAIL_INVALID, which is not a result of the simulated call.
        doThrow(new IllegalStateException("internal"))
                .when(transactionExecutionService)
                .execute(any(CallServiceParameters.class), anyLong());

        assertThat(refundableGasAfterFailure(request, MirrorEvmTransactionException.class))
                .isGreaterThanOrEqualTo(3_000_000L);
    }

    @Test
    void invalidInputOnSecondCallFailsRequestAndKeepsUnusedGasRefundable() {
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var firstCall = setSlot0Call(contract, 42);
        firstCall.setGas(1_000_000L);
        final var secondCall = getSlot0Call(contract);
        secondCall.setGas(2_000_000L);
        final var thirdCall = getSlot0Call(contract);
        thirdCall.setGas(3_000_123L);
        final var request = requestWithSingleEntry(firstCall, secondCall, thirdCall);

        doCallRealMethod()
                .doThrow(new BlockNumberNotFoundException())
                .when(transactionExecutionService)
                .execute(any(CallServiceParameters.class), anyLong());

        // The first call's unused gas, all of the failed call's gas and the gas of the call that did not run.
        assertThat(refundableGasAfterFailure(request, BlockNumberNotFoundException.class))
                .isGreaterThan(5_000_123L)
                .isLessThan(6_000_123L);
    }

    // CALL(gas, target, value = 1, no input, no output) then STOP.
    private static String forwardOneTinybarCode(final String target) {
        return "0x6000600060006000600173" + target.substring(2) + "5af100";
    }

    private static SimulateBlockStateCall entry(
            final List<StateOverride> stateOverrides, final ContractCallRequest... calls) {
        final var entry = new SimulateBlockStateCall();
        entry.setStateOverrides(stateOverrides);
        entry.setCalls(List.of(calls));
        return entry;
    }

    private static StateOverride codeOverride(final String address, final String code) {
        final var stateOverride = new StateOverride();
        stateOverride.setAddress(address);
        stateOverride.setBalance(100_000_000L);
        stateOverride.setCode(code);
        return stateOverride;
    }

    private static ContractCallRequest blockNumberCall() {
        final var call = new ContractCallRequest();
        call.setTo(BLOCK_NUMBER_CONTRACT);
        return call;
    }

    private static ContractCallRequest selfBalanceCall() {
        final var call = new ContractCallRequest();
        call.setTo(SELF_BALANCE_CONTRACT);
        return call;
    }

    private static ContractCallRequest timestampCall() {
        final var call = new ContractCallRequest();
        call.setTo(TIMESTAMP_CONTRACT);
        return call;
    }

    private static ContractCallRequest blockHashCall(final long blockNumber) {
        final var call = new ContractCallRequest();
        call.setTo(BLOCK_HASH_CONTRACT);
        call.setData(HEX_PREFIX + "%064x".formatted(blockNumber));
        return call;
    }

    private static ContractCallRequest loggerCall() {
        final var call = new ContractCallRequest();
        call.setTo(LOGGER);
        return call;
    }

    private static ContractCallRequest storeCall(final String data) {
        final var call = new ContractCallRequest();
        call.setTo(STORE_OR_READ);
        call.setData(data);
        return call;
    }

    private static ContractCallRequest valueCall(final String from, final String to) {
        final var call = new ContractCallRequest();
        call.setFrom(from);
        call.setTo(to);
        call.setValue(2L);
        return call;
    }

    private static String describeLog(final SimulateLog log) {
        return TRANSFER_EMITTER.equals(log.getAddress())
                ? describeTransfer(log)
                : "log by " + lastAddressBytes(log.getAddress());
    }

    private static String describeTransfer(final SimulateLog log) {
        return transfer(
                log.getTopics().get(1),
                log.getTopics().get(2),
                new BigInteger(log.getData().substring(2), 16).longValue());
    }

    private static String transfer(final String from, final String to, final long value) {
        return "%s->%s:%d".formatted(lastAddressBytes(from), lastAddressBytes(to), value);
    }

    private static String lastAddressBytes(final String addressOrTopic) {
        return addressOrTopic.substring(addressOrTopic.length() - 40).toLowerCase();
    }

    private static ContractCallRequest loggingCreateCall() {
        final var call = new ContractCallRequest();
        call.setData(CONSTRUCTOR_LOGGING_INIT_CODE);
        return call;
    }

    private static String createdAddress(final SimulateCallResult result) {
        return createdLog(result).getAddress();
    }

    private static SimulateLog createdLog(final SimulateCallResult result) {
        assertThat(result.getLogs()).hasSize(1);
        return result.getLogs().getFirst();
    }

    private ContractCallRequest transferCall(final Entity sender, final Entity receiver) {
        final var call = new ContractCallRequest();
        call.setFrom(getAliasAddressFromEntity(sender).toHexString());
        call.setTo(getAliasAddressFromEntity(receiver).toHexString());
        call.setValue(1000L);
        return call;
    }

    private ContractCallRequest setSlot0Call(final StorageContract contract, final long value) {
        final var call = new ContractCallRequest();
        call.setTo(contract.getContractAddress());
        call.setData(contract.send_setSlot0(BigInteger.valueOf(value)).encodeFunctionCall());
        return call;
    }

    private ContractCallRequest getSlot0Call(final StorageContract contract) {
        final var call = new ContractCallRequest();
        call.setTo(contract.getContractAddress());
        call.setData(contract.call_slot0().encodeFunctionCall());
        call.setFrom(Address.ZERO.toHexString());
        return call;
    }

    private StorageEntry storageEntry(final long value) {
        final var entry = new StorageEntry();
        entry.setKey(STORAGE_SLOT_0_KEY);
        entry.setValue("0x" + "%064x".formatted(value));
        return entry;
    }

    private StateOverride storageOverride(final StorageContract contract, final long value) {
        final var stateOverride = new StateOverride();
        stateOverride.setAddress(contract.getContractAddress());
        stateOverride.setState(List.of(storageEntry(value)));
        return stateOverride;
    }

    private static String withHexPrefix(final String hex) {
        return hex.startsWith("0x") ? hex : "0x" + hex;
    }

    // The gas the simulation hands back to the throttle when it fails.
    private long refundableGasAfterFailure(final SimulateRequest request, final Class<? extends Throwable> failure) {
        final var restoredGas = new AtomicLong(-1L);
        assertThatThrownBy(() -> contractSimulateService.simulate(request, totalGas(request), restoredGas::set))
                .isInstanceOf(failure);
        return restoredGas.get();
    }

    private SimulateResponse simulate(final SimulateRequest request) {
        return contractSimulateService.simulate(request, totalGas(request), restoredGas -> {});
    }

    private SimulateRequest requestWithSingleEntry(final ContractCallRequest... calls) {
        return requestWithEntries(List.of(calls));
    }

    @SafeVarargs
    private SimulateRequest requestWithEntries(final List<ContractCallRequest>... entryCalls) {
        final var entries = new ArrayList<SimulateBlockStateCall>(entryCalls.length);
        for (final var calls : entryCalls) {
            final var entry = new SimulateBlockStateCall();
            entry.setCalls(calls);
            entries.add(entry);
        }
        final var request = new SimulateRequest();
        request.setBlockStateCalls(entries);
        return request;
    }

    // The configured block period, which simulated blocks follow each other by.
    private long anchorInterval() {
        return evmProperties
                .getVersionedConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .blockPeriod()
                .toSeconds();
    }

    private long anchorTime() {
        return genesisRecordFile.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
    }

    // The gas the controller throttles and holds as refundable before the simulation runs.
    private static long totalGas(final SimulateRequest request) {
        long gas = 0L;
        for (final var blockStateCall : request.getBlockStateCalls()) {
            for (final var call : blockStateCall.getCalls()) {
                gas += call.getGas();
            }
        }
        return gas;
    }

    @SuppressWarnings("unchecked")
    private static BigInteger decodeUint256(final String hexResult) {
        return ((Uint256) FunctionReturnDecoder.decode(
                                hexResult, List.of(TypeReference.create((Class<Type>) (Class<?>) Uint256.class)))
                        .get(0))
                .getValue();
    }
}

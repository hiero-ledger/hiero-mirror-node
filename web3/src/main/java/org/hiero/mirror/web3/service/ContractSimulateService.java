// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hedera.node.app.blocks.schemas.V0560BlockStreamSchema.BLOCK_STREAM_INFO_STATE_ID;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.BYTECODE_STATE_ID;
import static com.hedera.node.app.service.contract.impl.schemas.V0490ContractSchema.STORAGE_STATE_ID;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.evm.contracts.execution.traceability.SimulateActionTracer.CONTRACT_LOG;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_SIMULATE;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.google.common.base.Suppliers;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.contract.ContractLoginfo;
import com.hedera.hapi.node.state.contract.SlotKey;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.SimulateCallError;
import org.hiero.mirror.rest.model.SimulateCallResult;
import org.hiero.mirror.rest.model.SimulateLog;
import org.hiero.mirror.rest.model.SimulateResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.evm.utils.EvmTokenUtils;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.hiero.mirror.web3.state.AccountStateOverrideApplier;
import org.hiero.mirror.web3.state.Utils;
import org.hiero.mirror.web3.state.keyvalue.AccountReadableKVState;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hyperledger.besu.crypto.Hash;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;

@Named
public class ContractSimulateService extends ContractCallService {

    // Error codes and message of Ethereum JSON-RPC clients for a reverted call and for any other failed execution.
    private static final int EXECUTION_ERROR_CODE = -32015;
    private static final String EXECUTION_REVERTED = "execution reverted";
    private static final int REVERT_ERROR_CODE = 3;

    // A later block follows the previous one by the network's block interval, unless its block_override sets the time.
    private static final long BLOCK_INTERVAL_SECONDS = 2L;
    // The block singletons are built from the block override, so a new block rebuilds them.
    private static final List<Integer> BLOCK_STATE_IDS = List.of(BLOCKS_STATE_ID, BLOCK_STREAM_INFO_STATE_ID);

    private final Web3Properties web3Properties;

    public ContractSimulateService(
            EvmProperties evmProperties,
            MeterRegistry meterRegistry,
            RecordFileService recordFileService,
            ThrottleProperties throttleProperties,
            TransactionExecutionService transactionExecutionService,
            Web3Properties web3Properties) {
        super(meterRegistry, recordFileService, evmProperties, throttleProperties, transactionExecutionService);
        this.web3Properties = web3Properties;
    }

    /**
     * Runs the simulation in {@code context}, which must be the bound {@link ContractCallContext}. Afterwards it holds
     * the refundable gas of the executed calls plus the gas of the calls that did not run.
     */
    public SimulateResponse simulate(final SimulateRequest request, final ContractCallContext context) {
        return new SimulateResponse().result(runSimulation(request, context));
    }

    // The address's long-zero number and the numbers of cached accounts aliased by it.
    private Set<Long> accountNums(final Map<Object, Object> accounts, final Bytes address) {
        final var accountNums = new HashSet<Long>();
        final var longZeroId = DomainUtils.fromEvmAddress(address.toByteArray());
        if (longZeroId != null) {
            accountNums.add(longZeroId.getNum());
        }
        for (final var cached : accounts.values()) {
            if (cached instanceof Account account && address.equals(account.alias()) && account.hasAccountId()) {
                accountNums.add(account.accountIdOrThrow().accountNumOrElse(0L));
            }
        }
        return accountNums;
    }

    // The tracer reserved a place for each contract log in the order logs were emitted. Without it, contract logs
    // follow the transfer logs.
    private void addContractLogs(final EvmTransactionResult result, final List<SimulateLog> logs) {
        final var functionResult = result.functionResult();
        final var contractLogs = functionResult != null ? functionResult.logInfo() : List.<ContractLoginfo>of();
        int reserved = 0;
        for (final var log : logs) {
            if (log == CONTRACT_LOG) {
                reserved++;
            }
        }

        if (reserved == contractLogs.size()) {
            int next = 0;
            for (int i = 0; i < logs.size(); i++) {
                if (logs.get(i) == CONTRACT_LOG) {
                    logs.set(i, toSimulateLog(contractLogs.get(next++)));
                }
            }
            return;
        }

        logs.removeIf(log -> log == CONTRACT_LOG);
        for (final var contractLog : contractLogs) {
            logs.add(toSimulateLog(contractLog));
        }
    }

    // An entry's overrides persist into later entries, and replace what the calls before it committed for the same
    // account, code or slot. Committed state is in the read cache, so overridden entries are updated or dropped there.
    private void applyStateOverrides(
            final ContractCallContext context,
            final List<StateOverride> activeOverrides,
            final List<StateOverride> overrides) {
        activeOverrides.addAll(overrides);
        context.applyStateOverrides(activeOverrides);

        final var accounts = context.getReadCacheState(AccountReadableKVState.STATE_ID);
        for (final var override : overrides) {
            final var address = Bytes.wrap(Utils.parseHex(override.getAddress()));
            // The last override of an address wins, as in the context's map.
            final var stateOverride = context.getStateOverrides().get(address);
            final var accountNums = accountNums(accounts, address);

            // Other committed account changes are kept.
            for (final var cached : accounts.entrySet()) {
                if (cached.getValue() instanceof Account account && isOverridden(account, address, accountNums)) {
                    cached.setValue(AccountStateOverrideApplier.withStateOverride(account, stateOverride));
                }
            }

            // Dropped code and slots are read again through the override.
            if (stateOverride.getCode() != null) {
                context.getReadCacheState(BYTECODE_STATE_ID)
                        .keySet()
                        .removeIf(cachedKey -> cachedKey instanceof ContractID contractId
                                && isOverridden(contractId, address, accountNums));
            }
            context.getReadCacheState(STORAGE_STATE_ID)
                    .keySet()
                    .removeIf(cachedKey -> cachedKey instanceof SlotKey slotKey
                            && isOverridden(slotKey.contractID(), address, accountNums)
                            && isOverriddenSlot(stateOverride, slotKey));
        }
    }

    // The entry's block_override, where a later entry's block number and time follow the previous block's by default.
    private BlockOverride blockOverride(
            final BlockOverride override, final long entryIndex, final long previousNumber, final long previousTime) {
        if (entryIndex == 0) {
            return override;
        }
        return BlockOverride.builder()
                .baseFeePerGas(override.baseFeePerGas())
                .blobBaseFee(override.blobBaseFee())
                .blockNumber(override.blockNumber() != null ? override.blockNumber() : previousNumber + 1)
                .feeRecipient(override.feeRecipient())
                .gasLimit(override.gasLimit())
                .prevRandao(override.prevRandao())
                .time(override.time() != null ? override.time() : previousTime + BLOCK_INTERVAL_SECONDS)
                .build();
    }

    private Address contractAddress(final ContractID contractID) {
        if (contractID == null) {
            return Address.ZERO;
        }
        if (contractID.hasEvmAddress()) {
            return Address.wrap(org.apache.tuweni.bytes.Bytes.wrap(
                    contractID.evmAddressOrThrow().toByteArray()));
        }
        final var entityId =
                EntityId.of(contractID.shardNum(), contractID.realmNum(), contractID.contractNumOrElse(0L));
        return EvmTokenUtils.toAddress(entityId);
    }

    private SimulateCallResult executeCall(
            final ContractExecutionParameters params,
            final ContractCallContext context,
            final Consumer<SimulateLog> logFinalizer) {
        context.setCallServiceParameters(params);
        final var result = doProcessCall(params, params.getGas(), false);
        final var logs = context.getLogs();
        addContractLogs(result, logs);
        logs.forEach(logFinalizer);
        return new SimulateCallResult()
                .gasUsed(result.gasUsed())
                .logs(logs)
                .returnData(result.contractCallResult())
                .success(true);
    }

    private SimulateCallResult failedResult(final MirrorEvmTransactionException e) {
        final var partialResult = e.getResult();
        final var returnData = StringUtils.defaultIfEmpty(e.getData(), HEX_PREFIX);
        return new SimulateCallResult()
                .error(toCallError(e, returnData))
                .gasUsed(partialResult != null ? partialResult.gasUsed() : 0L)
                .logs(List.of())
                .returnData(returnData)
                .success(false);
    }

    private boolean isOverridden(final Account account, final Bytes address, final Set<Long> accountNums) {
        return address.equals(account.alias())
                || (account.hasAccountId()
                        && accountNums.contains(account.accountIdOrThrow().accountNumOrElse(0L)));
    }

    private boolean isOverridden(
            @Nullable final ContractID contractId, final Bytes address, final Set<Long> accountNums) {
        if (contractId == null) {
            return false;
        }
        return contractId.hasEvmAddress()
                ? address.equals(contractId.evmAddressOrThrow())
                : accountNums.contains(contractId.contractNumOrElse(0L));
    }

    private boolean isOverriddenSlot(final StateOverride stateOverride, final SlotKey slotKey) {
        if (!stateOverride.getState().isEmpty()) {
            return true;
        }
        for (final var storageEntry : stateOverride.getStateDiff()) {
            if (Utils.hexEqualsBytes(storageEntry.getKey(), slotKey.key())) {
                return true;
            }
        }
        return false;
    }

    private List<SimulateCallResult> runSimulation(final SimulateRequest request, final ContractCallContext context) {
        if (evmProperties.isSharedWritableState()) {
            // Otherwise writes flush into a cross-request cache shared by other users' calls.
            throw new IllegalStateException(
                    "hiero.mirror.web3.evm.sharedWritableState must be disabled to use /contracts/simulate.");
        }

        final var anchor =
                recordFileService.findByBlockType(request.getBlock()).orElseThrow(BlockNumberNotFoundException::new);

        context.setApi(SIMULATE);
        context.setBlockSupplier(() -> anchor);
        context.setTraceTransfers(request.isTraceTransfers());

        final var timeout = web3Properties.getApi(SIMULATE).getResponse().getTimeout();
        final var activeOverrides = new ArrayList<StateOverride>();
        final var results = new ArrayList<SimulateCallResult>();
        final long anchorTime = anchor.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        long refundedGas = 0L; // refundable gas of the calls that ran
        long unexecutedGas = request.totalGas(); // gas of the calls that have not run yet
        long entryIndex = 0L;
        long blockNumber = anchor.getIndex();
        long blockTime = anchorTime;

        try {
            for (final var blockStateCall : request.getBlockStateCalls()) {
                // Each entry is its own block. The first one is the anchor block, unless overridden.
                final var blockOverride =
                        blockOverride(blockStateCall.getBlockOverride(), entryIndex, blockNumber, blockTime);
                blockNumber = blockOverride.blockNumber() != null ? blockOverride.blockNumber() : anchor.getIndex();
                blockTime = blockOverride.time() != null ? blockOverride.time() : anchorTime;
                context.setBlockOverride(blockOverride);
                for (final var blockStateId : BLOCK_STATE_IDS) {
                    context.getReadCacheState(blockStateId).clear();
                    context.getWriteCacheState(blockStateId).clear();
                }
                applyStateOverrides(context, activeOverrides, blockStateCall.getStateOverrides());

                final var block = new SimulatedBlock(anchor, entryIndex, blockNumber);
                final var logIndex = new AtomicLong();
                long transactionIndex = 0L;
                for (final var call : blockStateCall.getCalls()) {
                    // A timeout inside the executor would otherwise surface as a failed call.
                    context.failIfTimedOut(timeout);
                    final var params = ContractExecutionParameters.from(call, request.getBlock(), ETH_SIMULATE);
                    updateGasLimitMetric(params);
                    context.setLogs(new ArrayList<>());
                    if (request.isTraceTransfers()) {
                        context.getLogSnapshots().clear();
                        context.getFrameLogCounts().clear();
                    }
                    final var callTransactionIndex = transactionIndex;
                    // Only computed when the call has logs.
                    final var transactionHash =
                            Suppliers.memoize(() -> syntheticTransactionHash(params, block, callTransactionIndex));
                    final Consumer<SimulateLog> logFinalizer = log -> log.blockHash(block.hash())
                            .blockNumber(block.number())
                            .index(logIndex.getAndIncrement())
                            .transactionHash(transactionHash.get())
                            .transactionIndex(callTransactionIndex);

                    // From here on the call runs, and doProcessCall reports its refundable gas.
                    unexecutedGas -= call.getGas();
                    context.setRefundableGas(call.getGas());
                    try {
                        results.add(executeCall(params, context, logFinalizer));
                    } catch (final MirrorEvmTransactionException e) {
                        results.add(failedResult(e));
                    } finally {
                        refundedGas += context.getRefundableGas();
                        context.commit();
                    }
                    transactionIndex++;
                }
                entryIndex++;
            }
        } finally {
            context.setRefundableGas(refundedGas + unexecutedGas);
        }

        return results;
    }

    // Derived from the call's inputs and its position, so it differs between calls.
    private String syntheticTransactionHash(
            final ContractExecutionParameters params, final SimulatedBlock block, final long transactionIndex) {
        final var seed = org.apache.tuweni.bytes.Bytes.concatenate(
                params.getSender().getBytes(),
                params.getReceiver().getBytes(),
                org.apache.tuweni.bytes.Bytes.ofUnsignedLong(params.getValue()),
                org.apache.tuweni.bytes.Bytes.ofUnsignedLong(params.getGas()),
                org.apache.tuweni.bytes.Bytes.wrap(params.getCallData()),
                org.apache.tuweni.bytes.Bytes.ofUnsignedLong(block.number()),
                org.apache.tuweni.bytes.Bytes.ofUnsignedLong(transactionIndex));
        return Hash.keccak256(seed).toHexString();
    }

    private SimulateCallError toCallError(final MirrorEvmTransactionException e, final String returnData) {
        if (!CONTRACT_REVERT_EXECUTED.protoName().equals(e.getMessage())) {
            return new SimulateCallError()
                    .code(EXECUTION_ERROR_CODE)
                    .data(HEX_PREFIX)
                    .message(e.getMessage());
        }
        final var message =
                StringUtils.isBlank(e.getDetail()) ? EXECUTION_REVERTED : EXECUTION_REVERTED + ": " + e.getDetail();
        return new SimulateCallError().code(REVERT_ERROR_CODE).data(returnData).message(message);
    }

    private SimulateLog toSimulateLog(final ContractLoginfo contractLog) {
        final var topics = new ArrayList<String>(contractLog.topic().size());
        for (final var topic : contractLog.topic()) {
            topics.add(HEX_PREFIX + topic.toHex());
        }
        return new SimulateLog()
                .address(contractAddress(contractLog.contractID()).toHexString())
                .data(HEX_PREFIX + contractLog.data().toHex())
                .topics(topics);
    }

    // Blocks other than the anchor get a synthetic hash. Hashes are truncated to 32 bytes, as BLOCKHASH does.
    private record SimulatedBlock(String hash, long number) {

        SimulatedBlock(final RecordFile anchor, final long entryIndex, final long number) {
            this(blockHash(anchor, entryIndex, number), number);
        }

        private static String blockHash(final RecordFile anchor, final long entryIndex, final long number) {
            final var anchorHash = HEX_PREFIX + StringUtils.substring(anchor.getHash(), 0, 64);
            if (entryIndex == 0 && number == anchor.getIndex()) {
                return anchorHash;
            }
            final var seed = org.apache.tuweni.bytes.Bytes.concatenate(
                    org.apache.tuweni.bytes.Bytes.fromHexString(anchorHash),
                    org.apache.tuweni.bytes.Bytes.ofUnsignedLong(entryIndex),
                    org.apache.tuweni.bytes.Bytes.ofUnsignedLong(number));
            return Hash.keccak256(seed).toHexString();
        }
    }
}

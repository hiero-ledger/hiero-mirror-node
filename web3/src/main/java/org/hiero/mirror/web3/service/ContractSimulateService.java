// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.evm.contracts.execution.traceability.SimulateActionTracer.CONTRACT_LOG;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_SIMULATE;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.google.common.base.Suppliers;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.contract.ContractLoginfo;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordFile;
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
import org.hiero.mirror.web3.state.BlockOverrides;
import org.hiero.mirror.web3.state.BlockStateOverrides;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hyperledger.besu.crypto.Hash;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.NullMarked;

@Named
@NullMarked
public class ContractSimulateService extends ContractCallService {

    // Error codes and message of Ethereum JSON-RPC clients for a reverted call and for any other failed execution.
    private static final int EXECUTION_ERROR_CODE = -32015;
    private static final String EXECUTION_REVERTED = "execution reverted";
    private static final int REVERT_ERROR_CODE = 3;

    private final Web3Properties web3Properties;

    public ContractSimulateService(
            final EvmProperties evmProperties,
            final MeterRegistry meterRegistry,
            final RecordFileService recordFileService,
            final ThrottleProperties throttleProperties,
            final TransactionExecutionService transactionExecutionService,
            final Web3Properties web3Properties) {
        super(meterRegistry, recordFileService, evmProperties, throttleProperties, transactionExecutionService);
        this.web3Properties = web3Properties;
    }

    /**
     * Runs the simulation in {@code context}, which must be the bound {@link ContractCallContext} holding the gas of all
     * calls as {@link ContractCallContext#getRefundableGas() refundable gas}. Afterwards it holds the refundable gas of
     * the executed calls plus the gas of the calls that did not run.
     */
    public SimulateResponse simulate(final SimulateRequest request, final ContractCallContext context) {
        return new SimulateResponse().result(runSimulation(request, context));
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
                .error(new SimulateCallError())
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

        final var blockStateCalls = request.getBlockStateCalls();
        final var requestedBlockOverrides = new ArrayList<BlockOverride>(blockStateCalls.size());
        for (final var blockStateCall : blockStateCalls) {
            requestedBlockOverrides.add(blockStateCall.getBlockOverride());
        }
        final var blockOverrides = BlockOverrides.resolve(requestedBlockOverrides, anchor);
        final var timeout = web3Properties.getApi(SIMULATE).getResponse().getTimeout();
        final var results = new ArrayList<SimulateCallResult>();
        long refundedGas = 0L; // refundable gas of the calls that ran
        long unexecutedGas = context.getRefundableGas(); // gas of the calls that have not run yet
        int entryIndex = 0;

        try {
            for (final var blockStateCall : blockStateCalls) {
                final var blockOverride = blockOverrides.get(entryIndex);
                final long blockNumber =
                        blockOverride.blockNumber() != null ? blockOverride.blockNumber() : anchor.getIndex();
                context.setBlockOverride(blockOverride);
                BlockStateOverrides.apply(context, blockStateCall.getStateOverrides());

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
                    final long callTransactionIndex = transactionIndex;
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

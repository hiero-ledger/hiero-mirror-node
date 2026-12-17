// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_SIMULATE;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.google.common.base.Suppliers;
import com.google.common.primitives.Longs;
import com.hedera.node.config.data.BlockStreamConfig;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.util.SignatureUtils;
import org.hiero.mirror.rest.model.SimulateCallError;
import org.hiero.mirror.rest.model.SimulateCallResult;
import org.hiero.mirror.rest.model.SimulateLog;
import org.hiero.mirror.rest.model.SimulateResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.SimulateContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.state.BlockStateOverrides;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.utils.ByteUtils;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hyperledger.besu.datatypes.Log;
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
     * Runs the simulation in a new {@link ContractCallContext}, with the throttled {@code gas} of all calls. Once it
     * finishes, successfully or not, {@code restoreGas} receives the
     * {@link ContractCallContext#getRefundableGas() refundable gas} of the executed calls plus the gas of the calls that
     * did not run, so the caller can restore the throttle gas it did not use.
     */
    public SimulateResponse simulate(final SimulateRequest request, final long gas, final LongConsumer restoreGas) {
        return ContractCallContext.run(context -> {
            // Until the EVM runs, none of the reserved gas has been used, so all of it is refundable.
            context.setRefundableGas(gas);
            try {
                return new SimulateResponse().result(runSimulation(request, context));
            } finally {
                restoreGas.accept(context.getRefundableGas());
            }
        });
    }

    private SimulateCallResult executeCall(
            final ContractExecutionParameters params,
            final ContractCallContext context,
            final SimulateContext simulateContext,
            final Consumer<SimulateLog> logFinalizer) {
        context.setCallServiceParameters(params);
        final var result = doProcessCall(params, params.getGas(), false);
        // The tracer collected the logs of the call in the order they were emitted.
        final var callLogs = simulateContext.getLogs();
        final var logs = new ArrayList<SimulateLog>(callLogs.size());
        for (final var callLog : callLogs) {
            final var simulateLog = toSimulateLog(callLog);
            logFinalizer.accept(simulateLog);
            logs.add(simulateLog);
        }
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
        final var simulateContext = new SimulateContext(anchor, request.isTraceTransfers());
        context.setSimulateContext(simulateContext);

        // Validated before any call runs.
        final var blockPeriod = evmProperties
                .getVersionedConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .blockPeriod();
        final var blockStateCalls = request.getBlockStateCalls();
        BlockOverride previousBlock = null;
        for (final var blockStateCall : blockStateCalls) {
            final var blockOverride = blockStateCall.getBlockOverride();
            blockOverride.initialize(anchor, previousBlock, blockPeriod);
            previousBlock = blockOverride;
        }
        final var timeout = web3Properties.getApi(SIMULATE).getResponse().getTimeout();
        final var results = new ArrayList<SimulateCallResult>();
        long refundedGas = 0L; // refundable gas of the calls that ran
        long unexecutedGas = context.getRefundableGas(); // gas of the calls that have not run yet

        try {
            for (final var blockStateCall : blockStateCalls) {
                final var blockOverride = blockStateCall.getBlockOverride();
                final long blockNumber = Objects.requireNonNull(blockOverride.blockNumber());
                context.setBlockOverride(blockOverride);
                BlockStateOverrides.apply(context, blockStateCall.getStateOverrides());

                final var blockHash = simulateContext.blockHash(blockNumber).toHexString();
                final var logIndex = new AtomicLong();
                long transactionIndex = 0L;
                for (final var call : blockStateCall.getCalls()) {
                    // A timeout inside the executor would otherwise surface as a failed call.
                    context.failIfTimedOut(timeout);
                    final var params = ContractExecutionParameters.from(call, request.getBlock(), ETH_SIMULATE);
                    updateGasLimitMetric(params);
                    simulateContext.startCall();
                    final long callTransactionIndex = transactionIndex;
                    // Only computed when the call has logs.
                    final var transactionHash = Suppliers.memoize(
                            () -> syntheticTransactionHash(params, blockNumber, callTransactionIndex));
                    final Consumer<SimulateLog> logFinalizer = simulateLog -> simulateLog
                            .blockHash(blockHash)
                            .blockNumber(blockNumber)
                            .index(logIndex.getAndIncrement())
                            .transactionHash(transactionHash.get())
                            .transactionIndex(callTransactionIndex);

                    // From here on the call runs, and doProcessCall reports its refundable gas.
                    unexecutedGas -= call.getGas();
                    context.setRefundableGas(call.getGas());
                    try {
                        results.add(executeCall(params, context, simulateContext, logFinalizer));
                    } catch (final MirrorEvmTransactionException e) {
                        if (FAIL_INVALID.protoName().equals(e.getMessage())) {
                            // An internal error, not a result of the simulated call.
                            throw e;
                        }
                        results.add(failedResult(e));
                    } finally {
                        refundedGas += context.getRefundableGas();
                        context.commit();
                    }
                    transactionIndex++;
                }
            }
        } finally {
            context.setRefundableGas(refundedGas + unexecutedGas);
        }

        return results;
    }

    // Derived from the call's inputs and its position, so it differs between calls.
    private String syntheticTransactionHash(
            final ContractExecutionParameters params, final long blockNumber, final long transactionIndex) {
        final var seed = com.google.common.primitives.Bytes.concat(
                params.getSender().getBytes().toArrayUnsafe(),
                params.getReceiver().getBytes().toArrayUnsafe(),
                Longs.toByteArray(params.getValue()),
                Longs.toByteArray(params.getGas()),
                params.getCallData(),
                Longs.toByteArray(blockNumber),
                Longs.toByteArray(transactionIndex));
        return ByteUtils.wrapToWordSize(SignatureUtils.keccak256(seed));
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

    private SimulateLog toSimulateLog(final Log log) {
        final var topics = new ArrayList<String>(log.getTopics().size());
        for (final var topic : log.getTopics()) {
            topics.add(topic.toHexString());
        }
        return new SimulateLog()
                .address(log.getLogger().toHexString())
                .data(log.getData().toHexString())
                .topics(topics);
    }
}

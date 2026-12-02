// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.state.Utils.parseHex;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.google.common.base.Stopwatch;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Named;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.LongConsumer;
import lombok.CustomLog;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.ContractExecutionResult;
import org.hiero.mirror.web3.service.utils.BinaryGasEstimator;
import org.hiero.mirror.web3.throttle.ThrottleProperties;
import org.hiero.mirror.web3.viewmodel.StateOverride;

@CustomLog
@Named
public class ContractExecutionService extends ContractCallService {

    private final BinaryGasEstimator binaryGasEstimator;

    public ContractExecutionService(
            MeterRegistry meterRegistry,
            BinaryGasEstimator binaryGasEstimator,
            RecordFileService recordFileService,
            EvmProperties evmProperties,
            ThrottleProperties throttleProperties,
            TransactionExecutionService transactionExecutionService) {
        super(meterRegistry, recordFileService, evmProperties, throttleProperties, transactionExecutionService);
        this.binaryGasEstimator = binaryGasEstimator;
    }

    /**
     * Runs the call in {@code ctx}, which must be the bound {@link ContractCallContext}, and returns only the result hex
     * string. Afterwards {@code ctx} holds the {@link ContractCallContext#getRefundableGas() refundable gas} of the
     * executed call, or of the first call of a gas estimate, so the caller can return the throttle gas it did not use.
     */
    public String processCall(final ContractExecutionParameters params, final ContractCallContext ctx) {
        return processCallWithGas(params, ctx).result();
    }

    /**
     * Runs the call in a new {@link ContractCallContext} and returns only the result hex string. Once the call finishes,
     * successfully or not, {@code restoreGas} receives the {@link ContractCallContext#getRefundableGas() refundable
     * gas}, so the caller can restore the throttle gas it did not use.
     */
    public String processCall(final ContractExecutionParameters params, final LongConsumer restoreGas) {
        return ContractCallContext.run(ctx -> {
            // Until the EVM runs, none of the reserved gas has been used, so all of it is refundable.
            ctx.setRefundableGas(params.getGas());
            try {
                return processCall(params, ctx);
            } finally {
                restoreGas.accept(ctx.getRefundableGas());
            }
        });
    }

    /**
     * Runs the call in {@code ctx}, which must be the bound {@link ContractCallContext}, and returns both the result and
     * the gas used.
     */
    public ContractExecutionResult processCallWithGas(
            final ContractExecutionParameters params, final ContractCallContext ctx) {
        ctx.setApi(CALL);
        final var stopwatch = Stopwatch.createStarted();
        var stringResult = "";
        long gasUsed;

        try {
            updateGasLimitMetric(params);

            if (!params.getStateOverrides().isEmpty()) {
                final var addressToAccounts = new HashMap<com.hedera.pbj.runtime.io.buffer.Bytes, StateOverride>(
                        params.getStateOverrides().size());
                for (final var stateOverride : params.getStateOverrides()) {
                    final var address = stateOverride.getAddress();
                    addressToAccounts.put(
                            com.hedera.pbj.runtime.io.buffer.Bytes.wrap(parseHex(address)), stateOverride);
                }

                ctx.setStateOverrides(addressToAccounts);
            }

            ctx.setBlockOverride(params.getBlockOverride());

            Bytes result;
            if (params.isEstimate()) {
                result = estimateGas(params, ctx);
                gasUsed = result.toLong();
            } else {
                final var ethCallTxnResult = callContract(params, ctx);
                result = Objects.requireNonNullElse(
                        Bytes.fromHexString(ethCallTxnResult.contractCallResult()), Bytes.EMPTY);
                gasUsed = ethCallTxnResult.gasUsed();
            }

            stringResult = result.toHexString();
        } finally {
            log.debug("Processed request {} in {}: {}", params, stopwatch, stringResult);
        }

        return new ContractExecutionResult(stringResult, gasUsed);
    }

    /**
     * This method estimates the amount of gas required to execute a smart contract function. The estimation process
     * involves two steps:
     * <p>
     * 1. Firstly, a call is made with user inputted gas value (default and maximum value for this parameter is 15
     * million) to determine if the call estimation is possible. This step is intended to quickly identify any issues
     * that would prevent the estimation from succeeding.
     * <p>
     * 2. Finally, if the first step is successful, a binary search is initiated. The lower bound of the search is the
     * gas used in the first step, while the upper bound is the inputted gas parameter. A 5% safety margin is added
     * to the successful limit, independently of storage refunds.
     */
    private Bytes estimateGas(final ContractExecutionParameters params, final ContractCallContext context) {
        final var processingResult = callContract(params, context);
        final var gasUsedByInitialCall = processingResult.gasUsed();

        final var status = ResponseCodeEnum.SUCCESS.toString();
        final var estimatedGas = binaryGasEstimator.search(
                (totalGas, iterations) -> updateMetrics(params, totalGas, iterations, status),
                gas -> doProcessCall(params, gas, true),
                gasUsedByInitialCall,
                params.getGas());

        if (estimatedGas > evmProperties.getMaxGasLimit()) {
            throw new MirrorEvmTransactionException(
                    ResponseCodeEnum.MAX_GAS_LIMIT_EXCEEDED.name(),
                    "Gas estimate exceeds the maximum gas limit",
                    HEX_PREFIX,
                    processingResult);
        }

        return Bytes.ofUnsignedLong(estimatedGas);
    }
}

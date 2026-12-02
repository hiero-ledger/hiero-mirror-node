// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.utils;

import jakarta.inject.Named;
import java.util.function.LongFunction;
import java.util.function.ObjIntConsumer;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;

@CustomLog
@RequiredArgsConstructor
@Named
public class BinaryGasEstimator {

    // (gasUsed + 2300 call stipend) * 64 / 63 - gasUsed, rounded up: the 1/64 that EIP-150 withholds from a CALL.
    private static final long OPTIMISTIC_PROBE_OFFSET = 2_337L;
    private static final long OPTIMISTIC_PROBE_RESERVE_DIVISOR = 63L;

    private final EvmProperties properties;

    public long search(
            final ObjIntConsumer<Long> metricUpdater, final LongFunction<EvmTransactionResult> call, long lo, long hi) {
        final double errorRatio = properties.getEstimateGasErrorRatio();
        final int maxIterations = properties.getMaxGasEstimateRetriesCount();
        long prevGasLimit = lo;
        int iterationsMade = 0;
        long totalGasUsed = 0;

        // Any slack left between hi and the true minimum adds to the 5% safety margin below, and stopping once the
        // range
        // is within errorRatio of hi bounds that slack.
        final var contractCallContext = ContractCallContext.get();
        while (lo < hi - 1 && hi - lo >= hi * errorRatio && iterationsMade < maxIterations) {
            contractCallContext.reset();

            final long mid = nextGasLimit(lo, hi, iterationsMade == 0);

            // If modularizedServices is true - we call the safeCall function that handles if an exception is thrown
            final var transactionResult = safeCall(mid, call);

            iterationsMade++;

            final boolean err =
                    transactionResult == null || !transactionResult.isSuccessful() || transactionResult.gasUsed() < 0;
            final long gasUsed = err ? prevGasLimit : transactionResult.gasUsed();
            totalGasUsed += gasUsed;
            if (err || gasUsed == 0) {
                lo = mid;
            } else {
                hi = mid;
            }
            prevGasLimit = mid;
        }

        metricUpdater.accept(totalGasUsed, iterationsMade);

        // Refunds reduce gasUsed, not the gas limit required during execution. Pad the successful limit instead.
        // Add ceil(hi * 5%) with integer arithmetic and reject overflow rather than returning a smaller limit.
        return Math.addExact(hi, Math.ceilDiv(hi, 20));
    }

    /**
     * Returns the next gas limit to try: first the limit most calls succeed with, then a bisection whose step is capped
     * at lo, since the required limit is usually much closer to the gas used than to the requested gas.
     */
    private static long nextGasLimit(final long lo, final long hi, final boolean first) {
        final long half = (hi - lo) / 2;
        if (first) {
            return lo + Math.min(half, lo / OPTIMISTIC_PROBE_RESERVE_DIVISOR + OPTIMISTIC_PROBE_OFFSET);
        }
        return lo + (lo > 0 ? Math.min(half, lo) : half);
    }

    // This method is needed because within the modularized services if the contract call fails an exception is thrown
    // instead of transaction result with 'failed' status which will result in a failing test. This way we handle the
    // exception and return estimated gas
    private EvmTransactionResult safeCall(final long mid, final LongFunction<EvmTransactionResult> call) {
        try {
            return call.apply(mid);
        } catch (final Exception ignored) {
            log.info("Exception while calling contract for gas estimation");
            return null;
        }
    }
}

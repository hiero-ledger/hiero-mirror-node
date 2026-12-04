// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.utils;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.ESTIMATE_GAS_ERROR_MESSAGE;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.isWithinExpectedGasRange;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import org.assertj.core.data.Percentage;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.service.model.EvmTransactionResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@RequiredArgsConstructor
class BinaryGasEstimatorTest extends Web3IntegrationTest {
    private final BinaryGasEstimator binaryGasEstimator;
    private final EvmProperties properties;
    private final AtomicInteger iterations = new AtomicInteger(0);

    /**
     * @link BinaryGasEstimator is using slightly modified binary algorithm which is coupled to some exttend with the
     * gas used estimation and its metric updates. Here the logic of processing contact calls is replaced with a dummy
     * function, returning successful/failed HederaEvmTransactionProcessingResult with gasUsed value equal to the low
     * value, which corresponds to the intial gasUsed in the real world. The metric logic is replaced with a lambda
     * which counts the iterations count.
     */
    @DisplayName("binarySearch")
    @ParameterizedTest(name = "#{index} (low {0}, high {1}, iterationLimit{2}")
    @CsvSource({
        "23850, 100000, 4",
        "35000, 15_000_000, 4",
        "55555, 58333, 2",
        "77777, 81666, 2",
        "1_000_000, 1_000_000_000, 2",
        "21000, 15_000_000, 5",
        "21000, 50_000_000, 5"
    })
    void binarySearch(final long low, final long high, final int iterationLimit) {
        // First call with no failing contract calls for gasUsed reference
        final var regularCall = binaryGasEstimator.search(
                (a, b) -> iterations.addAndGet(b), unused -> createTxnResult(low, true), low, high);

        assertThat(regularCall)
                .as("result must not exceed the successful input limit plus its safety margin")
                .isBetween(low, high + high / 20 + (high % 20 == 0 ? 0 : 1));

        assertThat(regularCall)
                .as("result must be within the 20% range of the initial gasUsed(low param)")
                .isCloseTo(low, Percentage.withPercentage(20));

        assertThat(iterations.get()).as("iteration limit").isLessThanOrEqualTo(iterationLimit);
    }

    @DisplayName("binarySearchWithFailingCalls")
    @ParameterizedTest(name = "#{index} (low {0}, high {1}, regularCallGasUsage{2}")
    @CsvSource({
        "21000, 100000, 21617",
        "35000, 15_000_000, 35913",
        "1_000_000, 1_000_000_000, 1000952",
        "21000, 15_000_000, 21914",
        "21000, 50_000_000, 21914",
        "1_000_000, 1_000_000_000, 1000952"
    })
    void binarySearchWithFailingCalls(final long low, final long high, final int regularCallGasUsage) {
        // Call where every second contract call fails
        final var callResult = binaryGasEstimator.search(
                (a, b) -> iterations.addAndGet(b), unused -> createTxnResult(low, failEverySecondCall()), low, high);

        assertThat(callResult)
                .as("result must not exceed the successful input limit plus its safety margin")
                .isBetween(low, high + high / 20 + (high % 20 == 0 ? 0 : 1));
        assertThat(iterations.get())
                .as("iteration limit")
                .isLessThanOrEqualTo(properties.getMaxGasEstimateRetriesCount());

        // asserting that every revert while executing is treated like INSUFFICIENT_GAS
        assertThat(callResult)
                .as("estimated gas in search containing failed calls transactions is higher than the one with "
                        + "only successful transactions")
                .isGreaterThan(regularCallGasUsage);
    }

    @Test
    void searchDoesntExceedMaxIterations() {
        /*
         * With such values for low and high, iterations would over the maximum of 20, we test the
         * whether the condition in BinaryGasEstimator keeps the iteration under this 20 threshold.
         */
        final var low = 0;
        final var high = Long.MAX_VALUE / 2;
        binaryGasEstimator.search((a, b) -> iterations.addAndGet(b), unused -> createTxnResult(0, false), low, high);

        assertThat(iterations.get())
                .as("iteration limit")
                .isLessThanOrEqualTo(properties.getMaxGasEstimateRetriesCount());
    }

    @ParameterizedTest
    @CsvSource({
        "50000, 62500, 70000, 65625",
        "54427, 68033, 200000, 71435",
        "63735, 79668, 200000, 83652",
        "77426, 96782, 111784, 101622"
    })
    void searchAddsSafetyMarginToPreRefundGas(
            long postRefundGasUsed, long preRefundGasNeeded, long high, long minimumEstimate) {
        final long estimated = binaryGasEstimator.search(
                (_, b) -> iterations.addAndGet(b),
                gasLimit -> createTxnResult(postRefundGasUsed, gasLimit >= preRefundGasNeeded),
                postRefundGasUsed,
                high);

        assertThat(estimated).isGreaterThanOrEqualTo(minimumEstimate);
        assertThat(estimated * 20 / 21)
                .as("the estimate with its safety margin removed must still cover pre-refund execution")
                .isGreaterThanOrEqualTo(preRefundGasNeeded);
    }

    /**
     * Mirrors hedera-evm-testing hip1215-6-scheduleCallRecursion.test.js. The contract calls the HSS system contract
     * via CALL, so the lowest successful limit is the gas used plus the 63/64 forwarding reserve. The test derives the
     * expected number of recursive schedules as balance / (estimate * 71) and the network executed 9 of them. With a
     * coarse search, slack of up to 10% of the gas used stacked with the 5% margin (1,620,710) and lowered the
     * expectation to 8.
     */
    @Test
    void searchDoesNotStackSearchSlackWithMarginForRecursiveScheduleCall() {
        final long initialGasUsed = 1_437_577L;
        final long requiredGasLimit = initialGasUsed + (initialGasUsed - 21_000L) / 63;
        final long relayGasCap = 15_000_000L;
        final long tinybarsPerGas = 71L;
        final long contractBalance = 1_000_000_000L;
        final long actualRecursiveCalls = 9L;

        final long estimated = binaryGasEstimator.search(
                (_, b) -> iterations.addAndGet(b),
                gasLimit -> createTxnResult(initialGasUsed, gasLimit >= requiredGasLimit),
                initialGasUsed,
                relayGasCap);

        final long expectedFee = estimated * tinybarsPerGas;
        final long expectedCalls = (contractBalance - expectedFee) / expectedFee + 1;
        assertThat(estimated).isEqualTo(1_535_869L);
        assertThat(expectedCalls).isEqualTo(actualRecursiveCalls);
        assertThat(iterations.get()).isEqualTo(2);
    }

    /**
     * The first probe covers the gas used plus the EIP-150 call reserve, so most calls finish in a couple of EVM
     * executions. A failed probe (e.g. a storage refund) falls back to a bisection skewed toward the gas used.
     */
    @ParameterizedTest
    @CsvSource({
        // k6 contractCallEstimateReadStorage: every limit from the gas used up succeeds
        "6360000, 6360000, 15_000_000, 2",
        "1437577, 1460062, 15_000_000, 2",
        "21669, 26469, 15_000_000, 8",
        "21000, 21000, 15_000_000, 5"
    })
    void searchIterations(
            final long initialGasUsed, final long requiredGasLimit, final long high, final int maxIterations) {
        binaryGasEstimator.search(
                (_, b) -> iterations.addAndGet(b),
                gasLimit -> createTxnResult(initialGasUsed, gasLimit >= requiredGasLimit),
                initialGasUsed,
                high);

        assertThat(iterations.get()).isLessThanOrEqualTo(maxIterations);
    }

    @ParameterizedTest
    @CsvSource({
        // StorageContractTest.testUpdateSlot1Historical: clearing a slot refunds gas after execution
        "21669, 26469, 15_000_000",
        // HIP-1215 recursive scheduleCall: 63/64 forwarding reserve for the system contract call
        "1437577, 1460062, 15_000_000",
        "50000, 62500, 70000",
        "35000, 35000, 15_000_000"
    })
    void searchAddsSingleMarginOverRequiredGasLimit(
            final long initialGasUsed, final long requiredGasLimit, final long high) {
        final long estimated = binaryGasEstimator.search(
                (_, b) -> iterations.addAndGet(b),
                gasLimit -> createTxnResult(initialGasUsed, gasLimit >= requiredGasLimit),
                initialGasUsed,
                high);

        assertThat(estimated)
                .as("the estimate keeps the 5% margin over the lowest successful gas limit")
                .isGreaterThanOrEqualTo(requiredGasLimit + Math.ceilDiv(requiredGasLimit, 20));
        final long maxSuccessfulLimit =
                (long) Math.ceil(requiredGasLimit / (1 - properties.getEstimateGasErrorRatio()));
        assertThat(estimated)
                .as("search slack adds at most the error ratio on top of the 5% margin")
                .isLessThanOrEqualTo(maxSuccessfulLimit + Math.ceilDiv(maxSuccessfulLimit, 20));
        assertThat(iterations.get()).isLessThanOrEqualTo(properties.getMaxGasEstimateRetriesCount());
    }

    @Test
    void searchRejectsSafetyMarginOverflow() {
        assertThatThrownBy(() -> binaryGasEstimator.search(
                        (_, _) -> {}, _ -> createTxnResult(Long.MAX_VALUE, true), Long.MAX_VALUE, Long.MAX_VALUE))
                .isInstanceOf(ArithmeticException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {21_000L, 150_000L, 1_000_000L, 15_000_000L})
    void searchWhenInitialGasUsedEqualsMaxGasLimit(final long initialGasUsed) {
        final long maxGasLimit = initialGasUsed;
        final long estimated = binaryGasEstimator.search(
                (_, b) -> iterations.addAndGet(b),
                _ -> createTxnResult(initialGasUsed, true),
                initialGasUsed,
                maxGasLimit);

        assertThat(isWithinExpectedGasRange(estimated, initialGasUsed))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimated, initialGasUsed)
                .isTrue();
        assertThat(iterations.get()).isZero();
    }

    private EvmTransactionResult createTxnResult(final long gasUsed, final boolean isSuccessful) {
        if (!isSuccessful) {
            return new EvmTransactionResult(
                    ResponseCodeEnum.FAIL_INVALID,
                    ContractFunctionResult.newBuilder().gasUsed(gasUsed).build());
        }
        return new EvmTransactionResult(
                ResponseCodeEnum.SUCCESS,
                ContractFunctionResult.newBuilder().gasUsed(gasUsed).build());
    }

    private boolean failEverySecondCall() {
        return iterations.get() > 0 && iterations.get() % 2 == 0;
    }
}

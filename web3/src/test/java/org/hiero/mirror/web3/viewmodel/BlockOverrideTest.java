// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.apache.tuweni.bytes.Bytes32;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BlockOverrideTest {

    private static final long ANCHOR_NUMBER = 100L;
    private static final long ANCHOR_TIME = 1_700_000_000L;
    private static final Duration BLOCK_PERIOD = Duration.ofSeconds(2L);
    private static final RecordFile ANCHOR = RecordFile.builder()
            .index(ANCHOR_NUMBER)
            .consensusStart(ANCHOR_TIME * DomainUtils.NANOS_PER_SECOND + 5)
            .consensusEnd((ANCHOR_TIME + 5) * DomainUtils.NANOS_PER_SECOND)
            .build();

    @Test
    void emptyHasNoValues() {
        final var empty = BlockOverride.EMPTY;

        assertThat(empty.isEmpty()).isTrue();
        assertThat(BlockOverride.builder().build().isEmpty()).isTrue();
        assertThat(empty.baseFeePerGas()).isNull();
        assertThat(empty.blobBaseFee()).isNull();
        assertThat(empty.blockNumber()).isNull();
        assertThat(empty.feeRecipientAddress()).isNull();
        assertThat(empty.gasLimit()).isNull();
        assertThat(empty.prevRandaoBytes()).isNull();
        assertThat(empty.timeNanos()).isNull();
    }

    @Test
    void convertsEveryField() {
        final var override = BlockOverride.builder()
                .baseFeePerGas(Long.MAX_VALUE)
                .blobBaseFee(1L)
                .blockNumber(80L)
                .feeRecipient("0000000000000000000000000000000000000062")
                .gasLimit(15_000_000L)
                .prevRandao(123_456_789L)
                .time(1_793_619_195L)
                .build();

        assertThat(override.isEmpty()).isFalse();
        assertThat(override.baseFeePerGas()).isEqualTo(Long.MAX_VALUE);
        assertThat(override.blobBaseFee()).isEqualTo(1L);
        assertThat(override.blockNumber()).isEqualTo(80L);
        assertThat(override.feeRecipientAddress()).isEqualTo(Address.fromHexString("0x62"));
        assertThat(override.gasLimit()).isEqualTo(15_000_000L);
        assertThat(override.prevRandaoBytes()).isEqualTo(Bytes32.fromHexString("0x" + "0".repeat(57) + "75bcd15"));
        assertThat(override.timeNanos()).isEqualTo(DomainUtils.convertToNanosMax(1_793_619_195L, 0L));
    }

    @Test
    void convertsZeroValues() {
        final var override = BlockOverride.builder()
                .baseFeePerGas(0L)
                .blockNumber(0L)
                .prevRandao(0L)
                .time(0L)
                .build();

        assertThat(override.baseFeePerGas()).isZero();
        assertThat(override.blockNumber()).isZero();
        assertThat(override.prevRandaoBytes()).isEqualTo(Bytes32.ZERO);
        assertThat(override.timeNanos()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void blankFeeRecipientIsUnset(final String feeRecipient) {
        final var override = BlockOverride.builder().feeRecipient(feeRecipient).build();

        assertThat(override.feeRecipientAddress()).isNull();
    }

    @Test
    void saturatesTimeNanos() {
        final var override = BlockOverride.builder().time(Long.MAX_VALUE).build();

        assertThat(override.timeNanos()).isEqualTo(Long.MAX_VALUE);
    }

    // A traced bundle may set any block number and time. An unset one follows the previous block as a simulated one
    // does.
    @ParameterizedTest
    @CsvSource({
        ",, 101, 1700000002",
        "131,, 131, 1700000062",
        "50,, 50, 1700000002",
        "1000000,, 1000000, 1701999800",
        ", 5, 101, 5",
        "50, 5, 50, 5"
    })
    void initializeWithoutValidationAppliesTheOverrideAsGiven(
            final Long blockNumber, final Long time, final long expectedNumber, final long expectedTime) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, false);

        assertThat(override.blockNumber()).isEqualTo(expectedNumber);
        assertThat(override.time()).isEqualTo(expectedTime);
    }

    @ParameterizedTest
    @CsvSource({"9223372036854775807,, 1700000000", "100, 9223372036854775807, 1700000000", "100,, 9223372036854775807"
    })
    void initializeRejectsABlockNumberOrTimeThatOverflows(
            final long previousNumber, final Long blockNumber, final long previousTime) {
        final var override = BlockOverride.builder().blockNumber(blockNumber).build();

        assertThatThrownBy(() -> override.initialize(ANCHOR_NUMBER, previousNumber, previousTime, BLOCK_PERIOD, true))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("block_override.block_number or time is out of range");
    }

    // A trace takes any block number and time, so a value that would pass the largest one stays at it.
    @ParameterizedTest
    @CsvSource({
        "9223372036854775807,, 1700000000, 9223372036854775807, 1700000002",
        "100, 9223372036854775807, 1700000000, 9223372036854775807, 9223372036854775807",
        "100,, 9223372036854775807, 101, 9223372036854775807"
    })
    void initializeWithoutValidationStopsAtTheLargestBlockNumberAndTime(
            final long previousNumber,
            final Long blockNumber,
            final long previousTime,
            final long expectedNumber,
            final long expectedTime) {
        final var override = BlockOverride.builder().blockNumber(blockNumber).build();

        override.initialize(ANCHOR_NUMBER, previousNumber, previousTime, BLOCK_PERIOD, false);

        assertThat(override.blockNumber()).isEqualTo(expectedNumber);
        assertThat(override.time()).isEqualTo(expectedTime);
    }

    @Test
    void anchorTimeIsTheSelectedBlockStartInSeconds() {
        assertThat(BlockOverride.anchorTime(ANCHOR)).isEqualTo(ANCHOR_TIME);
    }

    @Test
    void initializeFollowsTheAnchorAndThenThePreviousBlock() {
        final var first = new BlockOverride();
        final var second = new BlockOverride();

        first.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, true);
        second.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER + 1, ANCHOR_TIME + 2, BLOCK_PERIOD, true);

        assertThat(first.blockNumber()).isEqualTo(ANCHOR_NUMBER + 1);
        assertThat(first.time()).isEqualTo(ANCHOR_TIME + 2);
        assertThat(second.blockNumber()).isEqualTo(ANCHOR_NUMBER + 2);
        assertThat(second.time()).isEqualTo(ANCHOR_TIME + 4);
    }

    @Test
    void initializeUsesTheBlockPeriodNotTheAnchorDuration() {
        final var block = new BlockOverride();
        final var afterSubSecondPeriod = new BlockOverride();

        block.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, Duration.ofSeconds(12L), true);
        afterSubSecondPeriod.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, Duration.ofMillis(500L), true);

        assertThat(block.time()).isEqualTo(ANCHOR_TIME + 12);
        // Block times must increase, so a block is at least a second after the previous one.
        assertThat(afterSubSecondPeriod.time()).isEqualTo(ANCHOR_TIME + 1);
    }

    @Test
    void initializeAdvancesTheTimeForEveryBlockNumberItSkips() {
        final var override =
                BlockOverride.builder().blockNumber(ANCHOR_NUMBER + 31).build();

        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER + 1, ANCHOR_TIME + 100, BLOCK_PERIOD, true);

        assertThat(override.time()).isEqualTo(ANCHOR_TIME + 100 + 30 * BLOCK_PERIOD.toSeconds());
    }

    @Test
    void initializeKeepsTheOverriddenFields() {
        final var override = BlockOverride.builder()
                .baseFeePerGas(1L)
                .blobBaseFee(2L)
                .blockNumber(ANCHOR_NUMBER + 10)
                .feeRecipient("0x0000000000000000000000000000000000000062")
                .gasLimit(3L)
                .prevRandao(4L)
                .time(ANCHOR_TIME + 100)
                .build();
        final var expected = override.toBuilder().build();

        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, true);

        assertThat(override).isEqualTo(expected);
    }

    @Test
    void initializeAllowsTheMaximumSpan() {
        final var override = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + BlockOverride.MAX_BLOCK_SPAN)
                .build();

        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, true);

        assertThat(override.blockNumber()).isEqualTo(ANCHOR_NUMBER + BlockOverride.MAX_BLOCK_SPAN);
    }

    @ParameterizedTest
    @CsvSource({"99,", "100,", ",1700000000", ",1699999999", "357,"})
    void firstBlockMustFollowTheAnchorWithinTheSpan(final Long blockNumber, final Long time) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, true))
                .isInstanceOf(InvalidParametersException.class);
    }

    @ParameterizedTest
    @CsvSource({"109,", "110,", ",1700000100", ",1700000050"})
    void laterBlockMustIncrease(final Long blockNumber, final Long time) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() ->
                        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER + 10, ANCHOR_TIME + 100, BLOCK_PERIOD, true))
                .isInstanceOf(InvalidParametersException.class);
    }

    @ParameterizedTest
    @CsvSource({"99,", "100,", ",1700000000", ",1699999999", "357,"})
    void initializeWithoutValidationAcceptsWhatASimulatedBlockRejects(final Long blockNumber, final Long time) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        override.initialize(ANCHOR_NUMBER, ANCHOR_NUMBER, ANCHOR_TIME, BLOCK_PERIOD, false);

        assertThat(override.blockNumber()).isNotNull();
        assertThat(override.time()).isNotNull();
    }
}

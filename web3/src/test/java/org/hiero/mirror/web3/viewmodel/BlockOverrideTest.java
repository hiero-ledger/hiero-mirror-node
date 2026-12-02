// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    // A 2 second block, ending a little before the next second.
    private static final RecordFile ANCHOR = RecordFile.builder()
            .index(ANCHOR_NUMBER)
            .consensusStart(ANCHOR_TIME * DomainUtils.NANOS_PER_SECOND + 5)
            .consensusEnd((ANCHOR_TIME + 2) * DomainUtils.NANOS_PER_SECOND - 10)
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

    @Test
    void initializeFollowsTheAnchorAndThenThePreviousBlock() {
        final var first = new BlockOverride();
        final var second = new BlockOverride();

        first.initialize(ANCHOR, null);
        second.initialize(ANCHOR, first);

        assertThat(first.blockNumber()).isEqualTo(ANCHOR_NUMBER + 1);
        assertThat(first.time()).isEqualTo(ANCHOR_TIME + 2);
        assertThat(second.blockNumber()).isEqualTo(ANCHOR_NUMBER + 2);
        assertThat(second.time()).isEqualTo(ANCHOR_TIME + 4);
    }

    @Test
    void initializeUsesTheAnchorBlockInterval() {
        final var anchor = ANCHOR.toBuilder()
                .consensusEnd((ANCHOR_TIME + 5) * DomainUtils.NANOS_PER_SECOND)
                .build();
        final var shortAnchor =
                ANCHOR.toBuilder().consensusEnd(ANCHOR.getConsensusStart()).build();
        final var block = new BlockOverride();
        final var afterShortAnchor = new BlockOverride();

        block.initialize(anchor, null);
        afterShortAnchor.initialize(shortAnchor, null);

        assertThat(block.time()).isEqualTo(ANCHOR_TIME + 5);
        // Block times must increase, so the interval is at least one second.
        assertThat(afterShortAnchor.time()).isEqualTo(ANCHOR_TIME + 1);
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

        override.initialize(ANCHOR, null);

        assertThat(override).isEqualTo(expected);
    }

    @Test
    void initializeAllowsTheMaximumSpan() {
        final var override = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + BlockOverride.MAX_BLOCK_SPAN)
                .build();

        override.initialize(ANCHOR, null);

        assertThat(override.blockNumber()).isEqualTo(ANCHOR_NUMBER + BlockOverride.MAX_BLOCK_SPAN);
    }

    @ParameterizedTest
    @CsvSource({"99,", "100,", ",1700000000", ",1699999999", "357,"})
    void firstBlockMustFollowTheAnchorWithinTheSpan(final Long blockNumber, final Long time) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> override.initialize(ANCHOR, null)).isInstanceOf(InvalidParametersException.class);
    }

    @ParameterizedTest
    @CsvSource({"109,", "110,", ",1700000100", ",1700000050"})
    void laterBlockMustIncrease(final Long blockNumber, final Long time) {
        final var previous = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + 10)
                .time(ANCHOR_TIME + 100)
                .build();
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> override.initialize(ANCHOR, previous)).isInstanceOf(InvalidParametersException.class);
    }
}

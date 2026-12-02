// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BlockOverridesTest {

    private static final long ANCHOR_NUMBER = 100L;
    private static final long ANCHOR_TIME = 1_700_000_000L;
    private static final RecordFile ANCHOR = RecordFile.builder()
            .index(ANCHOR_NUMBER)
            .consensusStart(ANCHOR_TIME * 1_000_000_000L + 5)
            .build();

    @Test
    void blocksFollowTheAnchorBlock() {
        final var resolved = BlockOverrides.resolve(List.of(BlockOverride.EMPTY, BlockOverride.EMPTY), ANCHOR);

        assertThat(resolved)
                .extracting(BlockOverride::blockNumber)
                .containsExactly(ANCHOR_NUMBER + 1, ANCHOR_NUMBER + 2);
        assertThat(resolved)
                .extracting(BlockOverride::time)
                .containsExactly(
                        ANCHOR_TIME + BlockOverrides.BLOCK_INTERVAL_SECONDS,
                        ANCHOR_TIME + 2 * BlockOverrides.BLOCK_INTERVAL_SECONDS);
    }

    @Test
    void blocksFollowTheOverriddenBlockAndKeepTheirOtherFields() {
        final var first = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + 10)
                .time(ANCHOR_TIME + 100)
                .build();
        final var second = BlockOverride.builder()
                .baseFeePerGas(1L)
                .blobBaseFee(2L)
                .feeRecipient("0x0000000000000000000000000000000000000062")
                .gasLimit(3L)
                .prevRandao(4L)
                .build();
        final var third = BlockOverride.builder().time(ANCHOR_TIME + 1000).build();

        final var resolved = BlockOverrides.resolve(List.of(first, second, third), ANCHOR);

        assertThat(resolved.get(0)).isEqualTo(first);
        assertThat(resolved.get(1))
                .isEqualTo(BlockOverride.builder()
                        .baseFeePerGas(1L)
                        .blobBaseFee(2L)
                        .blockNumber(ANCHOR_NUMBER + 11)
                        .feeRecipient("0x0000000000000000000000000000000000000062")
                        .gasLimit(3L)
                        .prevRandao(4L)
                        .time(ANCHOR_TIME + 102)
                        .build());
        assertThat(resolved.get(2).blockNumber()).isEqualTo(ANCHOR_NUMBER + 12);
        assertThat(resolved.get(2).time()).isEqualTo(ANCHOR_TIME + 1000);
    }

    @Test
    void blockNumberCanBeUpToTheMaximumSpanAhead() {
        final var override = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + BlockOverrides.MAX_BLOCK_SPAN)
                .build();

        assertThat(BlockOverrides.resolve(List.of(override), ANCHOR).getFirst().blockNumber())
                .isEqualTo(ANCHOR_NUMBER + BlockOverrides.MAX_BLOCK_SPAN);
    }

    @ParameterizedTest
    @CsvSource({"99,", "100,", ",1700000000", ",1699999999", "357,"})
    void firstBlockOverrideMustFollowTheAnchorWithinTheSpan(final Long blockNumber, final Long time) {
        final var override =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> BlockOverrides.resolve(List.of(override), ANCHOR))
                .isInstanceOf(InvalidParametersException.class);
    }

    @ParameterizedTest
    @CsvSource({"109,", "110,", ",1700000100", ",1700000050"})
    void laterBlockOverrideMustIncrease(final Long blockNumber, final Long time) {
        final var first = BlockOverride.builder()
                .blockNumber(ANCHOR_NUMBER + 10)
                .time(ANCHOR_TIME + 100)
                .build();
        final var later =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> BlockOverrides.resolve(List.of(first, later), ANCHOR))
                .isInstanceOf(InvalidParametersException.class);
    }
}

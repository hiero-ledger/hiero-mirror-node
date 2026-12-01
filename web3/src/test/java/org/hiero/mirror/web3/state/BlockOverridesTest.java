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
    void firstBlockKeepsItsOverride() {
        final var override = BlockOverride.builder().gasLimit(1L).build();

        assertThat(BlockOverrides.resolve(List.of(override), ANCHOR)).containsExactly(override);
    }

    @Test
    void laterBlocksFollowTheAnchorBlock() {
        final var resolved = BlockOverrides.resolve(List.of(BlockOverride.EMPTY, BlockOverride.EMPTY), ANCHOR);

        assertThat(resolved.getFirst()).isSameAs(BlockOverride.EMPTY);
        assertThat(resolved.getLast().blockNumber()).isEqualTo(ANCHOR_NUMBER + 1);
        assertThat(resolved.getLast().time()).isEqualTo(ANCHOR_TIME + BlockOverrides.BLOCK_INTERVAL_SECONDS);
    }

    @Test
    void laterBlocksFollowTheOverriddenBlockAndKeepTheirOtherFields() {
        final var first =
                BlockOverride.builder().blockNumber(256L).time(1_800_000_000L).build();
        final var second = BlockOverride.builder()
                .baseFeePerGas(1L)
                .blobBaseFee(2L)
                .feeRecipient("0x0000000000000000000000000000000000000062")
                .gasLimit(3L)
                .prevRandao(4L)
                .build();
        final var third = BlockOverride.builder().time(1_900_000_000L).build();

        final var resolved = BlockOverrides.resolve(List.of(first, second, third), ANCHOR);

        assertThat(resolved.get(1))
                .isEqualTo(BlockOverride.builder()
                        .baseFeePerGas(1L)
                        .blobBaseFee(2L)
                        .blockNumber(257L)
                        .feeRecipient("0x0000000000000000000000000000000000000062")
                        .gasLimit(3L)
                        .prevRandao(4L)
                        .time(1_800_000_002L)
                        .build());
        assertThat(resolved.get(2).blockNumber()).isEqualTo(258L);
        assertThat(resolved.get(2).time()).isEqualTo(1_900_000_000L);
    }

    @ParameterizedTest
    @CsvSource({"99,", "100,", ",1700000000", ",1699999999"})
    void laterOverrideMustIncrease(final Long blockNumber, final Long time) {
        final var later =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();

        assertThatThrownBy(() -> BlockOverrides.resolve(List.of(BlockOverride.EMPTY, later), ANCHOR))
                .isInstanceOf(InvalidParametersException.class);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;
import static org.hiero.mirror.web3.utils.ByteUtils.wrapToWordSize;

import java.util.HexFormat;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class HexEncoderTest {

    private final HexEncoder hexEncoder = new HexEncoder();

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 20, 32, 33, 100})
    void encodePrefixesHexOfAllBytes(final int length) {
        final var bytes = bytes(length);

        assertThat(hexEncoder.encode(bytes)).isEqualTo("0x" + HexFormat.of().formatHex(bytes));
    }

    @Test
    void encodeAfterLongerValueLeavesNoResidue() {
        hexEncoder.encode(bytes(100));

        assertThat(hexEncoder.encode(new byte[] {(byte) 0xab})).isEqualTo("0xab");
        assertThat(hexEncoder.word(new byte[] {(byte) 0xcd})).isEqualTo("0x" + "0".repeat(62) + "cd");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 31, 32, 33, 64})
    void wordMatchesWordSizeWrapping(final int length) {
        final var bytes = bytes(length);

        assertThat(hexEncoder.word(bytes)).hasSize(66).isEqualTo(wrapToWordSize(bytes));
    }

    @Test
    void wordOfNoBytesIsZero() {
        assertThat(hexEncoder.word(new byte[0])).isSameAs(ZERO_WORD);
    }

    @Test
    void wordPadsOnTheLeftAndKeepsTheLastBytes() {
        assertThat(hexEncoder.word(new byte[] {0x01, 0x02})).isEqualTo("0x" + "0".repeat(60) + "0102");
        assertThat(hexEncoder.word(bytes(33))).isEqualTo("0x" + HexFormat.of().formatHex(bytes(33), 1, 33));
    }

    private static byte[] bytes(final int length) {
        final var bytes = new byte[length];
        IntStream.range(0, length).forEach(i -> bytes[i] = (byte) (i * 7 + 0x81));
        return bytes;
    }
}

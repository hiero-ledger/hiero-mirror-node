// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HexFormat;
import java.util.Random;
import org.hiero.mirror.web3.service.prestate.HexBytesSerializer.HexReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class HexBytesSerializerTest {

    // Odd chunk sizes stop a read in the middle of a byte, and a chunk of one in the middle of the prefix
    @ParameterizedTest
    @CsvSource({"0, 1", "0, 16", "1, 1", "1, 3", "2, 1", "33, 1", "33, 2", "33, 3", "33, 7", "33, 64", "33, 1000"})
    void readerProducesPrefixedHexInChunks(final int length, final int chunkSize) throws IOException {
        final var bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        final var buffer = new char[chunkSize + 2];
        final var hex = new StringBuilder();

        try (final var reader = new HexReader(bytes)) {
            int read;
            while ((read = reader.read(buffer, 1, chunkSize)) != -1) {
                assertThat(read).isBetween(1, chunkSize);
                hex.append(buffer, 1, read);
            }
            assertThat(reader.read(buffer, 0, chunkSize)).isEqualTo(-1);
        }

        assertThat(hex).hasToString("0x" + HexFormat.of().formatHex(bytes));
    }

    @Test
    void readerReadsNothingWhenNothingIsRequested() throws IOException {
        try (final var reader = new HexReader(new byte[] {1})) {
            assertThat(reader.read(new char[4], 0, 0)).isZero();
        }
    }
}

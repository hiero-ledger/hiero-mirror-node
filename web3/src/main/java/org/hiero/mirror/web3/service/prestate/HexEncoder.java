// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import java.util.Arrays;
import java.util.HexFormat;
import org.jspecify.annotations.NullMarked;

/**
 * Encodes bytes as {@code 0x} prefixed hex strings for a single prestate request. The characters are staged in a reused
 * buffer that already starts with the prefix, so an encoding allocates nothing but the resulting string, whereas
 * prepending the prefix to a formatted hex string allocates every string twice. Not thread safe.
 *
 * <p>Digits come from a lookup table: {@link HexFormat} only formats in bulk into a new string, and its per digit
 * methods branch on every digit, which is several times slower on bytecode sized values.
 */
@NullMarked
final class HexEncoder {

    private static final byte[] DIGITS = digits();
    private static final byte[] PREFIX = HEX_PREFIX.getBytes(ISO_8859_1);
    private static final int PREFIX_LENGTH = PREFIX.length;
    private static final int WORD_SIZE_BYTES = 32;
    private static final int WORD_LENGTH = PREFIX_LENGTH + WORD_SIZE_BYTES * 2;
    private static final byte ZERO_DIGIT = '0';

    private byte[] buffer = prefixed(WORD_LENGTH);

    /**
     * Encodes the bytes as they are.
     */
    String encode(final byte[] bytes) {
        final int length = PREFIX_LENGTH + bytes.length * 2;
        if (length > buffer.length) {
            buffer = prefixed(length);
        }

        write(bytes, 0, PREFIX_LENGTH);
        return new String(buffer, 0, length, ISO_8859_1);
    }

    /**
     * Encodes the bytes as a 32 byte word, left padded with zeros or reduced to its last 32 bytes.
     */
    String word(final byte[] bytes) {
        if (bytes.length == 0) {
            return ZERO_WORD;
        }

        final int fromIndex = Math.max(0, bytes.length - WORD_SIZE_BYTES);
        final int position = WORD_LENGTH - (bytes.length - fromIndex) * 2;
        Arrays.fill(buffer, PREFIX_LENGTH, position, ZERO_DIGIT);
        write(bytes, fromIndex, position);
        return new String(buffer, 0, WORD_LENGTH, ISO_8859_1);
    }

    static char highDigit(final byte value) {
        return (char) DIGITS[(value >> 4) & 0xf];
    }

    static char lowDigit(final byte value) {
        return (char) DIGITS[value & 0xf];
    }

    private static byte[] digits() {
        final var hexFormat = HexFormat.of();
        final var digits = new byte[16];
        for (int i = 0; i < digits.length; i++) {
            digits[i] = (byte) hexFormat.toLowHexDigit(i);
        }
        return digits;
    }

    private static byte[] prefixed(final int length) {
        final var prefixed = new byte[length];
        System.arraycopy(PREFIX, 0, prefixed, 0, PREFIX_LENGTH);
        return prefixed;
    }

    private void write(final byte[] bytes, final int fromIndex, final int position) {
        int index = position;
        for (int i = fromIndex; i < bytes.length; i++) {
            final byte value = bytes[i];
            buffer[index++] = DIGITS[(value >> 4) & 0xf];
            buffer[index++] = DIGITS[value & 0xf];
        }
    }
}

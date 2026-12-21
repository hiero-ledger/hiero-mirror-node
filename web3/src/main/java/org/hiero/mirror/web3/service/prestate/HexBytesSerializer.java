// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import java.io.Reader;
import org.jspecify.annotations.NullMarked;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * Writes bytes as a {@code 0x} prefixed hex string. The characters are produced in chunks straight into the buffer of
 * the generator, so no hex string of the whole value is ever built.
 */
@NullMarked
final class HexBytesSerializer extends StdSerializer<byte[]> {

    private static final int PREFIX_LENGTH = HEX_PREFIX.length();

    HexBytesSerializer() {
        super(byte[].class);
    }

    @Override
    public void serialize(final byte[] value, final JsonGenerator generator, final SerializationContext context) {
        final var reader = new HexReader(value);
        generator.writeString(reader, reader.length);
    }

    /**
     * Reads the hex characters of the bytes without ever holding them all at once.
     */
    static final class HexReader extends Reader {

        private final byte[] bytes;
        private final int length;
        private int position;

        HexReader(final byte[] bytes) {
            this.bytes = bytes;
            this.length = PREFIX_LENGTH + bytes.length * 2;
        }

        @Override
        public void close() {
            // Nothing to release
        }

        @Override
        public int read(final char[] buffer, final int offset, final int count) {
            if (count == 0) {
                return 0;
            }

            final int end = Math.min(length, position + count);
            if (position >= end) {
                return -1;
            }

            int index = offset;
            final int start = position;

            // The prefix, and the low digit of a byte the previous read stopped in the middle of
            while (position < end && !isByteStart(position)) {
                buffer[index++] = charAt(position++);
            }

            // Whole bytes, two digits at a time
            int byteIndex = (position - PREFIX_LENGTH) >> 1;
            while (position + 1 < end) {
                final byte value = bytes[byteIndex++];
                buffer[index++] = HexEncoder.highDigit(value);
                buffer[index++] = HexEncoder.lowDigit(value);
                position += 2;
            }

            // The high digit of a byte this read stops in the middle of
            if (position < end) {
                buffer[index] = charAt(position++);
            }
            return position - start;
        }

        private static boolean isByteStart(final int charIndex) {
            return charIndex >= PREFIX_LENGTH && ((charIndex - PREFIX_LENGTH) & 1) == 0;
        }

        private char charAt(final int charIndex) {
            if (charIndex < PREFIX_LENGTH) {
                return HEX_PREFIX.charAt(charIndex);
            }

            final int hexIndex = charIndex - PREFIX_LENGTH;
            final byte value = bytes[hexIndex >> 1];
            return (hexIndex & 1) == 0 ? HexEncoder.highDigit(value) : HexEncoder.lowDigit(value);
        }
    }
}

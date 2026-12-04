// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.parameter;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A CLPR id, such as a channel id or a connector id, which is 32 bytes passed as hex with an optional 0x prefix.
 */
public record ClprId(byte[] bytes) {

    private static final int HEX_LENGTH = 64;
    private static final String INVALID = "Invalid CLPR ID";
    private static final String PREFIX = "0x";

    @Override
    public boolean equals(Object o) {
        return o instanceof ClprId other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return PREFIX + HexFormat.of().formatHex(bytes);
    }

    public static ClprId valueOf(final String id) {
        if (id == null) {
            throw new IllegalArgumentException(INVALID);
        }

        final int from = id.startsWith(PREFIX) ? PREFIX.length() : 0;
        if (id.length() - from != HEX_LENGTH) {
            throw new IllegalArgumentException(INVALID);
        }

        try {
            return new ClprId(HexFormat.of().parseHex(id, from, id.length()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(INVALID);
        }
    }
}

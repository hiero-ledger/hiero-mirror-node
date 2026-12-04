// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.parameter;

import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * A CLPR id, such as a channel id or a connector id, which is 32 bytes passed as hex with an optional 0x prefix.
 */
public record ClprId(byte[] bytes) {

    private static final Pattern PATTERN = Pattern.compile("^(?:0x)?([0-9a-f]{64})$", Pattern.CASE_INSENSITIVE);

    public static ClprId valueOf(String id) {
        final var matcher = PATTERN.matcher(id);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid CLPR ID");
        }

        return new ClprId(HexFormat.of().parseHex(matcher.group(1)));
    }
}

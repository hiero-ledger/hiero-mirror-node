// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import java.util.HexFormat;
import org.mapstruct.Mapper;

/** Maps byte arrays to 0x-prefixed hex strings without padding, for values that aren't fixed length. */
@Mapper
public interface BytesMapper {

    default String mapBytes(byte[] source) {
        return source != null ? "0x" + HexFormat.of().formatHex(source) : null;
    }
}

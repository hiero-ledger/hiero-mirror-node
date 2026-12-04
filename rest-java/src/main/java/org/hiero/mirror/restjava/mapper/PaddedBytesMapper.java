// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import org.apache.commons.codec.binary.Hex;
import org.apache.commons.lang3.StringUtils;
import org.mapstruct.Mapper;

/** Maps byte arrays to 0x-prefixed hex strings left-padded to 32 bytes. */
@Mapper
public interface PaddedBytesMapper {

    default String mapByteArrayToHexString(byte[] source) {
        if (source == null) {
            return null;
        }
        return "0x" + StringUtils.leftPad(Hex.encodeHexString(source), 64, '0');
    }
}

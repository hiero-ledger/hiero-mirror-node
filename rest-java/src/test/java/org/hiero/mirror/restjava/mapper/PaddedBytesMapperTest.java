// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class PaddedBytesMapperTest {

    private final PaddedBytesMapper mapper = new PaddedBytesMapperImpl();

    @Test
    void mapByteArrayToHexString() {
        assertThat(mapper.mapByteArrayToHexString(null)).isNull();
        assertThat(mapper.mapByteArrayToHexString(new byte[] {}))
                .isEqualTo("0x0000000000000000000000000000000000000000000000000000000000000000");
        assertThat(mapper.mapByteArrayToHexString(new byte[] {0x0A, 0x1B, 0x2C}))
                .isEqualTo("0x00000000000000000000000000000000000000000000000000000000000a1b2c");
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class BytesMapperTest {

    private final BytesMapper mapper = new BytesMapperImpl();

    @Test
    void mapBytes() {
        assertThat(mapper.mapBytes(null)).isNull();
        assertThat(mapper.mapBytes(new byte[] {})).isEqualTo("0x");
        assertThat(mapper.mapBytes(new byte[] {0x0A, 0x1B, 0x2C})).isEqualTo("0x0a1b2c");
    }
}

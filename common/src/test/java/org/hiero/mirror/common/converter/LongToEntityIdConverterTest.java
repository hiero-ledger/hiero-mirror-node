// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.common.domain.entity.EntityId;
import org.junit.jupiter.api.Test;

final class LongToEntityIdConverterTest {

    private final LongToEntityIdConverter converter = new LongToEntityIdConverter();

    @Test
    void convert() {
        assertThat(converter.convert(null)).isNull();
        assertThat(converter.convert(0L)).isSameAs(EntityId.EMPTY);
        assertThat(converter.convert(180146733873889290L)).isEqualTo(EntityId.of(10L, 10L, 10L));
        assertThat(converter.convert(-1L)).isEqualTo(EntityId.of(1023L, 65535L, 274877906943L));
    }
}

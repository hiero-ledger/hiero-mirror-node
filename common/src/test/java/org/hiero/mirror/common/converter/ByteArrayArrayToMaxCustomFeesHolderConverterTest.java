// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.common.domain.transaction.MaxCustomFeesHolder;
import org.junit.jupiter.api.Test;

final class ByteArrayArrayToMaxCustomFeesHolderConverterTest {

    private final ByteArrayArrayToMaxCustomFeesHolderConverter converter =
            new ByteArrayArrayToMaxCustomFeesHolderConverter();

    @Test
    void convert() {
        final byte[][] items = {{0x01}, {0x02, 0x03}};

        assertThat(converter.convert(items))
                .returns(items, MaxCustomFeesHolder::items)
                .isEqualTo(new MaxCustomFeesHolder(new byte[][] {{0x01}, {0x02, 0x03}}));
    }
}

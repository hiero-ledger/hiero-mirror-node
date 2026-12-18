// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.JDBCType;
import org.hiero.mirror.common.domain.transaction.MaxCustomFeesHolder;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

final class MaxCustomFeesHolderToJdbcValueConverterTest {

    private final MaxCustomFeesHolderToJdbcValueConverter converter = new MaxCustomFeesHolderToJdbcValueConverter();

    @Test
    void convert() {
        final byte[][] items = {{0x01}, {0x02, 0x03}};

        final var jdbcValue = converter.convert(new MaxCustomFeesHolder(items));

        assertThat(jdbcValue.getJdbcType()).isEqualTo(JDBCType.OTHER);
        assertThat(jdbcValue.getValue())
                .isInstanceOf(PGobject.class)
                .isEqualTo(ByteaArrays.toJdbcValue(items).getValue());
    }

    // Bound as a typed null so that the column is still written as bytea[] and not bytea
    @Test
    void convertNullItems() {
        final var jdbcValue = converter.convert(new MaxCustomFeesHolder(null));

        assertThat(jdbcValue.getJdbcType()).isEqualTo(JDBCType.OTHER);
        assertThat(jdbcValue.getValue()).isNull();
    }
}

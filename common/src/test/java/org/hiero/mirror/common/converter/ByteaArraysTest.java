// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.converter.ByteaArrays.BYTEA_ARRAY;

import java.sql.JDBCType;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

final class ByteaArraysTest {

    @Test
    void empty() {
        final var jdbcValue = ByteaArrays.toJdbcValue(new byte[0][]);

        assertThat(jdbcValue.getJdbcType()).isEqualTo(JDBCType.OTHER);
        assertThat(jdbcValue.getValue())
                .asInstanceOf(InstanceOfAssertFactories.type(PGobject.class))
                .returns(BYTEA_ARRAY, PGobject::getType)
                .returns("{}", PGobject::getValue);
    }

    // Each element is a quoted bytea hex literal with its backslash escaped; null elements are written as NULL
    @Test
    void toJdbcValue() {
        final var jdbcValue = ByteaArrays.toJdbcValue(new byte[][] {{0x01, (byte) 0xab}, null, {}});

        assertThat(jdbcValue.getJdbcType()).isEqualTo(JDBCType.OTHER);
        assertThat(jdbcValue.getValue())
                .asInstanceOf(InstanceOfAssertFactories.type(PGobject.class))
                .returns(BYTEA_ARRAY, PGobject::getType)
                .returns("{\"\\\\x01ab\",NULL,\"\\\\x\"}", PGobject::getValue);
    }
}

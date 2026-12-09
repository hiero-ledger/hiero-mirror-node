// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import java.sql.JDBCType;
import java.sql.SQLException;
import java.util.HexFormat;
import org.hiero.mirror.common.domain.transaction.MaxCustomFeesHolder;
import org.postgresql.util.PGobject;
import org.springframework.data.jdbc.core.mapping.JdbcValue;

/**
 * Builds the Postgres bytea[] values written by {@link ByteArrayArrayToJdbcValueConverter} and
 * {@link MaxCustomFeesHolderToJdbcValueConverter}. Columns (transaction.max_custom_fees) are mapped via
 * {@link MaxCustomFeesHolder}, as a bare {@code byte[][]} property doesn't work: Spring Data JDBC derives the column and
 * SQL type of array properties from the component type (BINARY for byte[]), binding parameters - including nulls, which
 * never reach a converter - as bytea instead of bytea[]. Query method parameters are never null and can be declared as
 * {@code byte[][]}.
 */
final class ByteaArrays {

    private static final String BYTEA_ARRAY = "bytea[]";
    private static final HexFormat HEX = HexFormat.of();
    // The bytea hex prefix \x, with its backslash escaped for the quoted array element
    private static final String HEX_PREFIX = "\\\\x";
    private static final String NULL = "NULL";

    private ByteaArrays() {}

    static JdbcValue toJdbcValue(byte[][] items) {
        final var sb = new StringBuilder("{");
        for (int i = 0; i < items.length; i++) {
            if (i > 0) {
                sb.append(',');
            }

            if (items[i] == null) {
                sb.append(NULL);
            } else {
                sb.append('"')
                        .append(HEX_PREFIX)
                        .append(HEX.formatHex(items[i]))
                        .append('"');
            }
        }
        sb.append('}');

        try {
            final var pgObject = new PGobject();
            pgObject.setType(BYTEA_ARRAY);
            pgObject.setValue(sb.toString());
            return JdbcValue.of(pgObject, JDBCType.OTHER);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create " + BYTEA_ARRAY + " PGobject", e);
        }
    }
}

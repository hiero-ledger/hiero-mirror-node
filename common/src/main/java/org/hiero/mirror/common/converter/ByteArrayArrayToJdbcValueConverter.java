// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.WritingConverter;
import org.springframework.data.jdbc.core.mapping.JdbcValue;

/**
 * Binds a {@code byte[][]} query method parameter as a single bytea[] value, e.g. for {@code = any(:param)}. Without it
 * Spring Data JDBC unwraps the nested array down to {@code byte} and fails to create the SQL array.
 */
@WritingConverter
public final class ByteArrayArrayToJdbcValueConverter implements Converter<byte[][], JdbcValue> {

    @Override
    public JdbcValue convert(byte[][] source) {
        return ByteaArrays.toJdbcValue(source);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import java.sql.JDBCType;
import org.hiero.mirror.common.domain.transaction.MaxCustomFeesHolder;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.WritingConverter;
import org.springframework.data.jdbc.core.mapping.JdbcValue;

@WritingConverter
public final class MaxCustomFeesHolderToJdbcValueConverter implements Converter<MaxCustomFeesHolder, JdbcValue> {

    @Override
    public JdbcValue convert(MaxCustomFeesHolder source) {
        final var items = source.items();
        if (items == null) {
            return JdbcValue.of(null, JDBCType.OTHER);
        }

        return ByteaArrays.toJdbcValue(items);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import org.hiero.mirror.common.domain.transaction.MaxCustomFeesHolder;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.ReadingConverter;

/**
 * Spring Data JDBC unwraps {@link java.sql.Array} column values via {@code Array.getArray()} before conversion, so
 * pgjdbc's {@code byte[][]} for a bytea[] column is the source type here.
 */
@ReadingConverter
public final class ByteArrayArrayToMaxCustomFeesHolderConverter implements Converter<byte[][], MaxCustomFeesHolder> {

    @Override
    public MaxCustomFeesHolder convert(byte[][] source) {
        return MaxCustomFeesHolder.of(source);
    }
}

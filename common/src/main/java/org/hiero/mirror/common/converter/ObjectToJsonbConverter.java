// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.hiero.mirror.common.converter.JsonbTypes.JSONB;
import static org.hiero.mirror.common.converter.JsonbTypes.READERS;
import static org.hiero.mirror.common.converter.ObjectToStringSerializer.OBJECT_MAPPER;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import org.hiero.mirror.common.domain.ListHolder;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.WritingConverter;

/** Writes a JSONB column. A {@link ListHolder} is written as its bare JSON array. */
@WritingConverter
public final class ObjectToJsonbConverter implements GenericConverter {

    @Override
    public Set<ConvertiblePair> getConvertibleTypes() {
        final var pairs = new HashSet<ConvertiblePair>();
        for (final var type : READERS.keySet()) {
            pairs.add(new ConvertiblePair(type, PGobject.class));
        }
        return pairs;
    }

    @Override
    public @Nullable Object convert(@Nullable Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
        if (source == null) {
            return null;
        }

        final var value = source instanceof ListHolder<?> holder ? holder.items() : source;
        try {
            final var pgObject = new PGobject();
            pgObject.setType(JSONB);
            pgObject.setValue(OBJECT_MAPPER.writeValueAsString(value));
            return pgObject;
        } catch (JsonProcessingException | SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}

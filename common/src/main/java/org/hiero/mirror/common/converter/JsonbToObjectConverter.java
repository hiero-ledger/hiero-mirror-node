// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.hiero.mirror.common.converter.JsonbTypes.READERS;

import java.util.HashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.ReadingConverter;

/** Reads a JSONB column, exposed by the driver as a {@link PGobject} or, on some paths, a plain string. */
@ReadingConverter
public final class JsonbToObjectConverter implements GenericConverter {

    @Override
    public Set<ConvertiblePair> getConvertibleTypes() {
        final var pairs = new HashSet<ConvertiblePair>();
        for (final var type : READERS.keySet()) {
            pairs.add(new ConvertiblePair(PGobject.class, type));
            pairs.add(new ConvertiblePair(String.class, type));
        }
        return pairs;
    }

    @Override
    public @Nullable Object convert(@Nullable Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
        final var json = source instanceof PGobject pgObject ? pgObject.getValue() : (String) source;
        if (json == null || json.isEmpty()) {
            return null;
        }

        return READERS.get(targetType.getType()).apply(json);
    }
}

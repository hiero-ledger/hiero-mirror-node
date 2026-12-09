// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.hiero.mirror.common.converter.OrdinalEnums.TYPES;

import java.util.HashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.ReadingConverter;

/** Reads an enum listed in {@code OrdinalEnums} from its ordinal. */
@ReadingConverter
public final class IntegerToOrdinalEnumConverter implements GenericConverter {

    @Override
    public Set<ConvertiblePair> getConvertibleTypes() {
        final var pairs = new HashSet<ConvertiblePair>();
        for (final var type : TYPES.keySet()) {
            pairs.add(new ConvertiblePair(Integer.class, type));
        }
        return pairs;
    }

    @Override
    public @Nullable Object convert(@Nullable Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
        if (source == null) {
            return null;
        }

        // Like Hibernate's ORDINAL mapping, an ordinal outside the enum fails the read instead of reading as null
        return TYPES.get(targetType.getType())[(Integer) source];
    }
}

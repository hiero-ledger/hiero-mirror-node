// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.hiero.mirror.common.converter.OrdinalEnums.TYPES;

import java.util.HashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.WritingConverter;

/** Writes an enum listed in {@code OrdinalEnums} as its ordinal. */
@WritingConverter
public final class OrdinalEnumToIntegerConverter implements GenericConverter {

    @Override
    public Set<ConvertiblePair> getConvertibleTypes() {
        final var pairs = new HashSet<ConvertiblePair>();
        for (final var type : TYPES.keySet()) {
            pairs.add(new ConvertiblePair(type, Integer.class));
        }
        return pairs;
    }

    @Override
    public @Nullable Object convert(@Nullable Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
        return source == null ? null : ((Enum<?>) source).ordinal();
    }
}

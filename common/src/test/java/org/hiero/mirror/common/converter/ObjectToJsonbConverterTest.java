// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.converter.JsonbTypes.READERS;

import java.util.ArrayList;
import java.util.List;
import org.hiero.mirror.common.domain.node.ServiceEndpoint;
import org.hiero.mirror.common.domain.token.FixedFee;
import org.hiero.mirror.common.domain.token.FixedFeesHolder;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter.ConvertiblePair;

final class ObjectToJsonbConverterTest {

    private final ObjectToJsonbConverter converter = new ObjectToJsonbConverter();
    private final JsonbToObjectConverter reader = new JsonbToObjectConverter();

    @Test
    void convertibleTypes() {
        assertThat(converter.getConvertibleTypes())
                .containsExactlyInAnyOrderElementsOf(READERS.keySet().stream()
                        .map(type -> new ConvertiblePair(type, PGobject.class))
                        .toList());
    }

    @Test
    void convertNull() {
        assertThat(converter.convert(
                        null, TypeDescriptor.valueOf(FixedFeesHolder.class), TypeDescriptor.valueOf(PGobject.class)))
                .isNull();
    }

    @Test
    void writesListHolderAsBareArray() {
        final var holder = FixedFeesHolder.of(new ArrayList<>(List.of(
                FixedFee.builder().amount(1L).build(),
                FixedFee.builder().amount(2L).build())));

        final var jsonb = write(holder);

        assertThat(jsonb.getType()).isEqualTo("jsonb");
        assertThat(jsonb.getValue()).startsWith("[").endsWith("]").doesNotContain("items");
        assertThat(read(jsonb, FixedFeesHolder.class)).isEqualTo(holder);
    }

    @Test
    void writesObjectAsJsonObject() {
        final var endpoint = new ServiceEndpoint("node0.example.com", "", 443);

        final var jsonb = write(endpoint);

        assertThat(jsonb.getType()).isEqualTo("jsonb");
        assertThat(jsonb.getValue()).startsWith("{").endsWith("}");
        assertThat(read(jsonb, ServiceEndpoint.class)).isEqualTo(endpoint);
    }

    private Object read(PGobject jsonb, Class<?> type) {
        return reader.convert(jsonb, TypeDescriptor.valueOf(PGobject.class), TypeDescriptor.valueOf(type));
    }

    private PGobject write(Object source) {
        return (PGobject) converter.convert(
                source, TypeDescriptor.valueOf(source.getClass()), TypeDescriptor.valueOf(PGobject.class));
    }
}

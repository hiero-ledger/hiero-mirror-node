// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.common.domain.token.FixedFee;
import org.hiero.mirror.common.domain.token.FixedFeesHolder;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;

final class JsonbJdbcConvertersTest {

    private final JsonbJdbcConverters.JsonbToObject jsonbToObject = new JsonbJdbcConverters.JsonbToObject();

    // Like the Hibernate JSON mapping: the list is read as is, null elements included, and can be appended to
    @Test
    void readsListAsIs() throws Exception {
        final var jsonb = new PGobject();
        jsonb.setType("jsonb");
        jsonb.setValue("[null]");

        final var holder = (FixedFeesHolder) jsonbToObject.convert(
                jsonb, TypeDescriptor.valueOf(PGobject.class), TypeDescriptor.valueOf(FixedFeesHolder.class));

        assertThat(holder).isNotNull();
        assertThat(holder.items()).containsExactly((FixedFee) null);
        holder.items().add(FixedFee.builder().amount(1L).build());
        assertThat(holder.items()).hasSize(2);
    }
}

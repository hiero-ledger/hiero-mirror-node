// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.annotation.Id;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.mapping.Embedded;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;

@ExtendWith(MockitoExtension.class)
class AssignedIdDataAccessStrategyTest {

    @Mock
    private JdbcConverter converter;

    @Mock
    private DataAccessStrategy delegate;

    @Mock
    private NamedParameterJdbcOperations operations;

    private AssignedIdDataAccessStrategy strategy;

    @BeforeEach
    void setup() {
        strategy = new AssignedIdDataAccessStrategy(
                delegate, new JdbcMappingContext(), converter, operations, JdbcPostgresDialect.INSTANCE);
    }

    @Test
    void updateFailsOnEmbeddedProperty() {
        final var instance = new EmbeddedValue(new Key(1L, 2L), new Value(3L));

        assertThatThrownBy(() -> strategy.update(instance, EmbeddedValue.class))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageStartingWith("Unable to update embedded property value of");
        verifyNoInteractions(delegate, operations);
    }

    @Test
    void updateFailsOnEntityProperty() {
        final var instance = new EntityValue(new Key(1L, 2L), new Value(3L));

        assertThatThrownBy(() -> strategy.update(instance, EntityValue.class))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageStartingWith("Unable to update entity property value of");
        verifyNoInteractions(delegate, operations);
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class EmbeddedValue {

        @Embedded.Nullable
        @Id
        private Key id;

        @Embedded.Nullable
        private Value value;
    }

    // Value has no write converter, so Spring Data JDBC maps it as a related entity
    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class EntityValue {

        @Embedded.Nullable
        @Id
        private Key id;

        private Value value;
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class Key {
        private long first;
        private long second;
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class Value {
        private long amount;
    }
}

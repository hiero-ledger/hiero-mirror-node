// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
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
import org.springframework.data.jdbc.core.convert.Identifier;
import org.springframework.data.jdbc.core.convert.InsertSubject;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.conversion.IdValueSource;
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
    void insertBatchWithAllIdsProvided() {
        final var subjects = List.of(subject(new PrimitiveId(0L)), subject(new PrimitiveId(1L)));

        assertThat(strategy.insert(subjects, PrimitiveId.class, IdValueSource.GENERATED))
                .containsExactly(0L, 1L);
        verify(delegate).insert(subjects, PrimitiveId.class, IdValueSource.PROVIDED);
        verifyNoInteractions(operations);
    }

    @Test
    void insertBatchWithMissingIdDelegates() {
        final var subjects = List.of(subject(new BoxedId(1L)), subject(new BoxedId(null)));
        final var generated = new Object[] {1L, 2L};
        doReturn(generated).when(delegate).insert(subjects, BoxedId.class, IdValueSource.GENERATED);

        assertThat(strategy.insert(subjects, BoxedId.class, IdValueSource.GENERATED))
                .isSameAs(generated);
        verifyNoInteractions(operations);
    }

    @Test
    void insertNotGeneratedDelegates() {
        final var instance = new PrimitiveId(1L);

        assertThat(strategy.insert(instance, PrimitiveId.class, Identifier.empty(), IdValueSource.NONE))
                .isNull();
        verify(delegate).insert(instance, PrimitiveId.class, Identifier.empty(), IdValueSource.NONE);
        verifyNoInteractions(operations);
    }

    @Test
    void insertNullIdDelegates() {
        final var instance = new BoxedId(null);
        doReturn(1L).when(delegate).insert(instance, BoxedId.class, Identifier.empty(), IdValueSource.GENERATED);

        assertThat(strategy.insert(instance, BoxedId.class, Identifier.empty(), IdValueSource.GENERATED))
                .isEqualTo(1L);
        verifyNoInteractions(operations);
    }

    // Spring Data JDBC treats a primitive zero id as absent and would expect the database to generate it
    @Test
    void insertPrimitiveZeroIdAsProvided() {
        final var instance = new PrimitiveId(0L);

        assertThat(strategy.insert(instance, PrimitiveId.class, Identifier.empty(), IdValueSource.GENERATED))
                .isEqualTo(0L);
        verify(delegate).insert(instance, PrimitiveId.class, Identifier.empty(), IdValueSource.PROVIDED);
        verifyNoInteractions(operations);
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

    private static <T> InsertSubject<T> subject(T instance) {
        return InsertSubject.describedBy(instance, Identifier.empty());
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class BoxedId {

        @Id
        private Long id;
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
    static class PrimitiveId {

        @Id
        private long id;
    }

    @AllArgsConstructor
    @Data
    @NoArgsConstructor
    static class Value {
        private long amount;
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;

@ExtendWith(MockitoExtension.class)
class MergingJdbcRepositoryTest {

    @Mock
    private JdbcConverter converter;

    @Mock
    private JdbcAggregateOperations entityOperations;

    private JdbcMappingContext mappingContext;

    private MergingJdbcRepository<Item, Long> repository;

    @BeforeEach
    void setup() {
        mappingContext = new JdbcMappingContext();
        doReturn(mappingContext).when(converter).getMappingContext();
        repository = repository(Item.class);
    }

    @Test
    void insertDoesNotRead() {
        final var existing = new Item(1L, false);
        doReturn(existing).when(entityOperations).insert(existing);

        assertThat(repository.insert(existing)).isSameAs(existing);
        verify(entityOperations).insert(existing);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveAllEmpty() {
        assertThat(repository.saveAll(List.of())).isEmpty();
        verifyNoInteractions(entityOperations);
    }

    @Test
    void saveAllExistingMergesEach() {
        final var plainRepository = repository(PlainItem.class);
        final var existing = new PlainItem(1L);
        final var missing = new PlainItem(2L);
        doReturn(true).when(entityOperations).existsById(1L, PlainItem.class);
        doReturn(false).when(entityOperations).existsById(2L, PlainItem.class);
        doReturn(existing).when(entityOperations).update(existing);
        doReturn(missing).when(entityOperations).insert(missing);

        assertThat(plainRepository.saveAll(List.of(existing, missing))).containsExactly(existing, missing);
        final var inOrder = inOrder(entityOperations);
        inOrder.verify(entityOperations).existsById(1L, PlainItem.class);
        inOrder.verify(entityOperations).update(existing);
        inOrder.verify(entityOperations).existsById(2L, PlainItem.class);
        inOrder.verify(entityOperations).insert(missing);
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void saveAllNewInsertsInOneBatch() {
        final var items = List.of(new Item(1L, true), new Item(2L, true));
        doReturn(items).when(entityOperations).insertAll(items);

        assertThat(repository.saveAll(items)).isSameAs(items);
        verify(entityOperations).insertAll(items);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveExistingUpdates() {
        final var existing = new Item(1L, false);
        doReturn(true).when(entityOperations).existsById(1L, Item.class);
        doReturn(existing).when(entityOperations).update(existing);

        assertThat(repository.save(existing)).isSameAs(existing);
        verify(entityOperations).existsById(1L, Item.class);
        verify(entityOperations).update(existing);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveMissingInserts() {
        final var missing = new Item(1L, false);
        doReturn(false).when(entityOperations).existsById(1L, Item.class);
        doReturn(missing).when(entityOperations).insert(missing);

        assertThat(repository.save(missing)).isSameAs(missing);
        verify(entityOperations).existsById(1L, Item.class);
        verify(entityOperations).insert(missing);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveNewInserts() {
        final var newItem = new Item(1L, true);
        doReturn(newItem).when(entityOperations).insert(newItem);

        assertThat(repository.save(newItem)).isSameAs(newItem);
        verify(entityOperations).insert(newItem);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveNonPersistableWithIdMerges() {
        final var plainRepository = repository(PlainItem.class);
        final var existing = new PlainItem(1L);
        doReturn(true).when(entityOperations).existsById(1L, PlainItem.class);
        doReturn(existing).when(entityOperations).update(existing);

        assertThat(plainRepository.save(existing)).isSameAs(existing);
        verify(entityOperations).existsById(1L, PlainItem.class);
        verify(entityOperations).update(existing);
        verifyNoMoreInteractions(entityOperations);
    }

    @Test
    void saveNonPersistableWithoutIdInserts() {
        final var plainRepository = repository(PlainItem.class);
        final var newItem = new PlainItem(null);
        doReturn(newItem).when(entityOperations).insert(newItem);

        assertThat(plainRepository.save(newItem)).isSameAs(newItem);
        verify(entityOperations).insert(newItem);
        verifyNoMoreInteractions(entityOperations);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            existsById, java.lang.Object, SUPPORTS
            findAll, , REQUIRED
            findAllById, java.lang.Iterable, SUPPORTS
            findById, java.lang.Object, SUPPORTS
            insert, java.lang.Object, REQUIRED
            """)
    void transactionPropagation(String name, Class<?> parameterType, Propagation propagation) throws Exception {
        final var method = parameterType == null
                ? MergingJdbcRepository.class.getMethod(name)
                : MergingJdbcRepository.class.getMethod(name, parameterType);

        final var attribute =
                new AnnotationTransactionAttributeSource().getTransactionAttribute(method, MergingJdbcRepository.class);

        assertThat(attribute).isNotNull();
        assertThat(attribute.getPropagationBehavior()).isEqualTo(propagation.value());
    }

    @Test
    void updateDoesNotRead() {
        final var newItem = new Item(1L, true);
        doReturn(newItem).when(entityOperations).update(newItem);

        assertThat(repository.update(newItem)).isSameAs(newItem);
        verify(entityOperations).update(newItem);
        verifyNoMoreInteractions(entityOperations);
    }

    @SuppressWarnings("unchecked")
    private <T> MergingJdbcRepository<T, Long> repository(Class<T> type) {
        final var entity = (RelationalPersistentEntity<T>) mappingContext.getRequiredPersistentEntity(type);
        return new MergingJdbcRepository<>(entityOperations, entity, converter);
    }

    record Item(@Id Long id, @Transient boolean newItem) implements Persistable<Long> {

        @Override
        public Long getId() {
            return id;
        }

        @Override
        public boolean isNew() {
            return newItem;
        }
    }

    record PlainItem(@Id Long id) {}
}

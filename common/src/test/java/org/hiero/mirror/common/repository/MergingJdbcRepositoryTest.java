// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;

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
    void saveAllBatchesRunsOfNewEntitiesInOrder() {
        final var new1 = new Item(1L, true);
        final var new2 = new Item(2L, true);
        final var existing = new Item(3L, false);
        final var new4 = new Item(4L, true);
        final var missing = new Item(5L, false);
        final var batches = new ArrayList<List<Item>>();
        // Copy each batch when it's inserted, since the repository reuses the list for the next run
        doAnswer(invocation -> {
                    final var batch = toList(invocation.getArgument(0));
                    batches.add(batch);
                    return batch;
                })
                .when(entityOperations)
                .insertAll(any());
        doReturn(true).when(entityOperations).existsById(3L, Item.class);
        doReturn(false).when(entityOperations).existsById(5L, Item.class);
        doReturn(existing).when(entityOperations).update(existing);
        doReturn(missing).when(entityOperations).insert(missing);

        final var result = repository.saveAll(List.of(new1, new2, existing, new4, missing));

        assertThat(result).containsExactly(new1, new2, existing, new4, missing);
        assertThat(batches).containsExactly(List.of(new1, new2), List.of(new4));
        final var inOrder = inOrder(entityOperations);
        inOrder.verify(entityOperations).insertAll(any());
        inOrder.verify(entityOperations).existsById(3L, Item.class);
        inOrder.verify(entityOperations).update(existing);
        inOrder.verify(entityOperations).insertAll(any());
        inOrder.verify(entityOperations).existsById(5L, Item.class);
        inOrder.verify(entityOperations).insert(missing);
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void saveAllEmpty() {
        assertThat(repository.saveAll(List.of())).isEmpty();
        verifyNoInteractions(entityOperations);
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

    @SuppressWarnings("unchecked")
    private <T> MergingJdbcRepository<T, Long> repository(Class<T> type) {
        final var entity = (RelationalPersistentEntity<T>) mappingContext.getRequiredPersistentEntity(type);
        return new MergingJdbcRepository<>(entityOperations, entity, converter);
    }

    private static List<Item> toList(Iterable<Item> items) {
        final var list = new ArrayList<Item>();
        items.forEach(list::add);
        return list;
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

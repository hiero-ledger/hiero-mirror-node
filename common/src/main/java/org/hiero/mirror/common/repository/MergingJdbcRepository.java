// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Persistable;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.repository.support.SimpleJdbcRepository;
import org.springframework.data.mapping.PersistentEntity;
import org.springframework.data.util.Streamable;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Preserves the JPA save() semantics the code base was written against: new entities (Persistable.isNew() or a null
 * id) are inserted, everything else is merged - updated when the row already exists in the database and inserted
 * otherwise. Spring Data JDBC's default save() decides between insert and update purely from in-memory state, which
 * breaks aggregates with manually assigned ids.
 *
 * <p>The merge reads the row before writing it. Production code that knows whether the row exists calls insert() or
 * update() from {@link InsertUpdateRepository} instead, which skip that read.
 *
 * <p>The single statement reads join the caller's transaction if there is one rather than each opening and committing a
 * read-only transaction of its own.
 */
@Transactional(readOnly = true)
public class MergingJdbcRepository<T, ID> extends SimpleJdbcRepository<T, ID> implements InsertUpdateRepository<T> {

    private final JdbcAggregateOperations entityOperations;
    private final PersistentEntity<T, ?> entity;

    public MergingJdbcRepository(
            JdbcAggregateOperations entityOperations, PersistentEntity<T, ?> entity, JdbcConverter converter) {
        super(entityOperations, entity, converter);
        this.entityOperations = entityOperations;
        this.entity = entity;
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    @Override
    public boolean existsById(ID id) {
        return super.existsById(id);
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    @Override
    public List<T> findAllById(Iterable<ID> ids) {
        return super.findAllById(ids);
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    @Override
    public Optional<T> findById(ID id) {
        return super.findById(id);
    }

    @Transactional
    @Override
    public <S extends T> S insert(S instance) {
        return entityOperations.insert(instance);
    }

    @Transactional
    @Override
    public <S extends T> S save(S instance) {
        if (isNew(instance)) {
            return entityOperations.insert(instance);
        }

        final var id = entity.getIdentifierAccessor(instance).getRequiredIdentifier();
        return entityOperations.existsById(id, entity.getType())
                ? entityOperations.update(instance)
                : entityOperations.insert(instance);
    }

    /**
     * Saves a batch of one entity class, for which isNew() gives the same answer for every entity: a Persistable entity
     * always returns true and any other entity has an assigned id. New entities are inserted with one batched
     * insertAll(). Others are merged one by one like save(), since Spring Data JDBC's updateAll() silently skips a row
     * that doesn't exist.
     */
    @Transactional
    @Override
    public <S extends T> List<S> saveAll(Iterable<S> entities) {
        final var iterator = entities.iterator();
        if (!iterator.hasNext()) {
            return List.of();
        }

        if (isNew(iterator.next())) {
            // JdbcAggregateTemplate returns a List, so this never copies
            final var inserted = entityOperations.insertAll(entities);
            return inserted instanceof List<S> list
                    ? list
                    : Streamable.of(inserted).toList();
        }

        final var result = new ArrayList<S>();
        for (final var instance : entities) {
            result.add(save(instance));
        }
        return result;
    }

    @Transactional
    @Override
    public <S extends T> S update(S instance) {
        return entityOperations.update(instance);
    }

    private boolean isNew(T instance) {
        if (instance instanceof Persistable<?> persistable) {
            return persistable.isNew();
        }

        return entity.getIdentifierAccessor(instance).getIdentifier() == null;
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_ENTITY;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_HISTORICAL;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_SYSTEM_ACCOUNT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ALIAS;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ENTITY;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_EVM_ADDRESS;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface EntityRepository extends CrudRepository<Entity, Long> {

    @Caching(
            cacheable = {
                @Cacheable(
                        cacheNames = CACHE_NAME,
                        cacheManager = CACHE_MANAGER_ENTITY,
                        unless = "@spelHelper.isNullOrEmpty(#result)"),
                @Cacheable(
                        cacheNames = CACHE_NAME,
                        cacheManager = CACHE_MANAGER_SYSTEM_ACCOUNT,
                        condition =
                                "#entityId < 1000 && !T(org.hiero.mirror.web3.common.ContractCallContext).isBalanceCallSafe()",
                        unless = "@spelHelper.isNullOrEmpty(#result)")
            })
    @Query("select * from entity where id = :entityId and deleted = false")
    Optional<Entity> findByIdAndDeletedIsFalse(Long entityId);

    @Cacheable(
            cacheNames = CACHE_NAME_EVM_ADDRESS,
            cacheManager = CACHE_MANAGER_ENTITY,
            key = "@spelHelper.getCacheKey(#alias)",
            unless = "@spelHelper.isNullOrEmpty(#result)")
    // Not derived: Spring Data JDBC treats byte[] as a multi-valued property and can't build a query on it
    @Query("select * from entity where evm_address = :alias and deleted = false")
    Optional<Entity> findByEvmAddressAndDeletedIsFalse(byte[] alias);

    @Cacheable(
            cacheNames = CACHE_NAME_ALIAS,
            cacheManager = CACHE_MANAGER_ENTITY,
            key = "@spelHelper.getCacheKey(#alias)",
            unless = "@spelHelper.isNullOrEmpty(#result)")
    @Query("""
        select *
        from entity
        where (evm_address = :alias or alias = :alias) and deleted is not true
        """)
    Optional<Entity> findByEvmAddressOrAliasAndDeletedIsFalse(byte[] alias);

    /**
     * Retrieves the state of an entity by its evm address at a given block timestamp, selecting the row whose
     * timestamp_range contains the block timestamp and returning it only if the entity was not deleted at that point in
     * time. If the entity had already been deleted at or before the block timestamp, an empty Optional is returned.
     *
     * @param evmAddress      the evm address of the entity to be retrieved.
     * @param blockTimestamp  the block timestamp used to filter the results.
     * @return an Optional containing the entity's state at the specified timestamp.
     *         If there is no record found for the given criteria, an empty Optional is returned.
     */
    @Cacheable(cacheNames = CACHE_NAME_EVM_ADDRESS, cacheManager = CACHE_MANAGER_HISTORICAL, sync = true)
    @Query("""
            with entity_cte as (
                select id
                from entity
                where evm_address = :evmAddress and created_timestamp <= :blockTimestamp
                order by created_timestamp desc
                limit 1
            )
            (
                select *
                from entity e
                where e.deleted is not true
                and e.id = (select id from entity_cte)
                and lower(e.timestamp_range) <= :blockTimestamp
            )
            union all
            (
                select * from (
                    select *
                    from entity_history eh
                    where eh.id = (select id from entity_cte)
                    and lower(eh.timestamp_range) <= :blockTimestamp
                    order by lower(eh.timestamp_range) desc
                    limit 1
                ) latest_history
                where deleted is not true and timestamp_range @> :blockTimestamp
            )
            order by timestamp_range desc
            limit 1
            """)
    Optional<Entity> findActiveByEvmAddressAndTimestamp(byte[] evmAddress, long blockTimestamp);

    /**
     * Retrieves the state of an entity by its alias at a given block timestamp, selecting the row whose timestamp_range
     * contains the block timestamp and returning it only if the entity was not deleted at that point in time. If the
     * entity had already been deleted at or before the block timestamp, an empty Optional is returned.
     *
     * @param alias           the alias of the entity to be retrieved.
     * @param blockTimestamp  the block timestamp used to filter the results.
     * @return an Optional containing the entity's state at the specified timestamp.
     *         If there is no record found for the given criteria, an empty Optional is returned.
     */
    @Cacheable(cacheNames = CACHE_NAME_ALIAS, cacheManager = CACHE_MANAGER_HISTORICAL, sync = true)
    @Query("""
            with entity_cte as (
                select id
                from entity
                where created_timestamp <= :blockTimestamp and (evm_address = :alias or alias = :alias)
                order by created_timestamp desc
                limit 1
            )
            (
                select *
                from entity e
                where e.deleted is not true
                and e.id = (select id from entity_cte)
                and lower(e.timestamp_range) <= :blockTimestamp
            )
            union all
            (
                select * from (
                    select *
                    from entity_history eh
                    where eh.id = (select id from entity_cte)
                    and lower(eh.timestamp_range) <= :blockTimestamp
                    order by lower(eh.timestamp_range) desc
                    limit 1
                ) latest_history
                where deleted is not true and timestamp_range @> :blockTimestamp
            )
            order by timestamp_range desc
            limit 1
            """)
    Optional<Entity> findActiveByEvmAddressOrAliasAndTimestamp(byte[] alias, long blockTimestamp);

    /**
     * Retrieves the most recent state of each entity matching any of the given evm addresses or aliases up to a given
     * block timestamp. Address resolution uses the current {@code entity} row (the same source as
     * {@link #findActiveByEvmAddressOrAliasAndTimestamp(byte[], long)}), then the newest non-deleted version active at
     * or before the block timestamp is taken from {@code entity} or {@code entity_history}.
     *
     * @param addresses      the evm addresses or aliases to look up.
     * @param blockTimestamp the block timestamp used to filter the results.
     * @return the list of active entities (at most one per resolved entity ID); addresses with no active version are
     *     omitted.
     */
    @Query("""
            with entity_cte as (
                select id
                from entity
                where created_timestamp <= :blockTimestamp and (evm_address in (:addresses) or alias in (:addresses))
            )
            select distinct on (id) *
            from (
                (
                    select *
                    from entity
                    where id in (select id from entity_cte)
                    and deleted is not true
                    and timestamp_range @> :blockTimestamp
                )
                union all
                (
                    select *
                    from entity_history
                    where id in (select id from entity_cte)
                    and deleted is not true
                    and timestamp_range @> :blockTimestamp
                )
            ) as merged
            order by id, lower(timestamp_range) desc
            """)
    List<Entity> findActiveByEvmAddressesOrAliasesAndTimestamp(Collection<byte[]> addresses, long blockTimestamp);

    /**
     * Retrieves the state of an entity by its ID at a given block timestamp.
     * The method considers both the current state of the entity and its historical states,
     * selecting the row whose timestamp_range contains the block timestamp, and returns it only
     * if the entity was not deleted at that point in time. If the entity had already been deleted
     * at or before the block timestamp, an empty Optional is returned.
     *
     * @param id              the ID of the entity to be retrieved.
     * @param blockTimestamp  the block timestamp used to filter the results.
     * @return an Optional containing the entity's state at the specified timestamp.
     *         If there is no record found for the given criteria, an empty Optional is returned.
     */
    @Cacheable(cacheNames = CACHE_NAME_ENTITY, cacheManager = CACHE_MANAGER_HISTORICAL, sync = true)
    @Query("""
                    (
                        select *
                        from entity
                        where id = :id and lower(timestamp_range) <= :blockTimestamp
                        and deleted is not true
                    )
                    union all
                    (
                        select * from (
                            select *
                            from entity_history
                            where id = :id and lower(timestamp_range) <= :blockTimestamp
                            order by lower(timestamp_range) desc
                            limit 1
                        ) latest_history
                        where deleted is not true and timestamp_range @> :blockTimestamp
                    )
                    order by timestamp_range desc
                    limit 1
                    """)
    Optional<Entity> findActiveByIdAndTimestamp(long id, long blockTimestamp);

    /**
     * Retrieves the state of each requested entity by ID at a given consensus timestamp, consolidating the current
     * {@code entity} row and any matching {@code entity_history} rows. Unlike the active lookups, deleted states are
     * returned too so callers can tell an entity deleted at the timestamp apart from one that did not exist.
     *
     * <p>Only the columns the prestate tracer needs are selected: a transaction may touch up to the touched-account
     * limit of entities, and loading each as a full entity with its key, memo and remaining columns costs several times
     * the memory. A null {@code deleted} is read as {@code false}, and a null {@code created_timestamp} or
     * {@code ethereum_nonce} as zero.
     *
     * <p>The current row of an entity holds its state from {@code lower(timestamp_range)} onwards, so the history is
     * only read for the entities whose current row starts after the timestamp. It is read per entity with a lateral
     * join through the index on {@code entity_history (id, lower(timestamp_range))}, taking the latest state that
     * starts at or before the timestamp, so that only one index entry is read per entity however long its history.
     * Filtering the history by {@code timestamp_range @> :timestamp} instead makes the planner combine the index on
     * the IDs with the GiST index on {@code timestamp_range}, which covers the states of all the entities at the
     * timestamp and is too slow to read when it is not cached.
     *
     * <p>The lateral join is driven by the {@code entity} rows rather than by the requested IDs, since Citus does not
     * support a {@code LIMIT} in a lateral subquery that references a table function such as {@code unnest}. Both
     * tables are distributed by {@code id} and colocated, so the join is pushed down to the shards. Every entity has a
     * current row, so no state of its history is missed.
     *
     * @param ids       the entity IDs to look up.
     * @param timestamp the consensus timestamp the returned states must contain.
     * @return at most one row per requested ID; IDs with no state at the timestamp are omitted.
     */
    @Query("""
                    select
                        id,
                        cast(type as text) as type,
                        coalesce(deleted, false) as deleted,
                        evm_address,
                        alias,
                        coalesce(created_timestamp, 0) as created_timestamp,
                        lower(timestamp_range) as timestamp_lower,
                        coalesce(ethereum_nonce, 0) as ethereum_nonce
                    from (
                        select id, type, deleted, evm_address, alias, created_timestamp, timestamp_range,
                            ethereum_nonce
                        from entity
                        where id = any(cast(:ids as bigint[]))
                          and timestamp_range @> :timestamp
                        union all
                        select h.id, h.type, h.deleted, h.evm_address, h.alias, h.created_timestamp, h.timestamp_range,
                            h.ethereum_nonce
                        from entity as e
                        join lateral (
                            select id, type, deleted, evm_address, alias, created_timestamp, timestamp_range,
                                ethereum_nonce
                            from entity_history
                            where id = e.id
                              and lower(timestamp_range) <= :timestamp
                            order by lower(timestamp_range) desc
                            limit 1
                        ) as h on true
                        where e.id = any(cast(:ids as bigint[]))
                          and lower(e.timestamp_range) > :timestamp
                          and h.timestamp_range @> :timestamp
                    ) as state
                    """)
    List<PrestateEntity> findStatesByIdsAndTimestamp(Long[] ids, long timestamp);

    @Query("""
                    select id
                    from entity
                    order by id desc
                    limit 1
                    """)
    Long findMaxId();
}

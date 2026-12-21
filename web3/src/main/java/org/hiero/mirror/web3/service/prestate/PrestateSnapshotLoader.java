// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ACCOUNT_BALANCE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ENTITY;

import jakarta.inject.Named;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.web3.repository.AccountBalanceRepository;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;

/**
 * Loads the state of the touched accounts and contracts around a transaction, and works out which of them the
 * transaction and its child records created.
 *
 * <p>The states and balances are pinned to an already ingested transaction, so they never change and are cached. What
 * is cached are the immutable maps the snapshot is made of rather than the rows of the queries, so that a cached entry
 * only holds the few fields the tracer reads and a cache hit needs no conversion at all.
 */
@Named
@RequiredArgsConstructor
@NullMarked
final class PrestateSnapshotLoader {

    /**
     * Following child records of a transaction, such as hollow account creations by an EVM lazy create, use the
     * consensus timestamps {@code parent + 1}, {@code parent + 2}, ... up to the network's {@code maxFollowingRecords},
     * which is 50.
     */
    private static final long MAX_FOLLOWING_CHILD_RECORDS = 50L;

    /**
     * Preceding child records of a transaction, such as hollow account creations before the transaction executes, use
     * the consensus timestamps {@code parent - 1}, {@code parent - 2}, ... down to the network's
     * {@code maxPrecedingRecords}, which is 3.
     */
    private static final long MAX_PRECEDING_CHILD_RECORDS = 3L;

    private final AccountBalanceRepository accountBalanceRepository;
    private final EntityRepository entityRepository;

    @Qualifier(CACHE_MANAGER_PRESTATE)
    private final CacheManager prestateCacheManager;

    private final SystemEntity systemEntity;
    private final TransactionRepository transactionRepository;

    /**
     * The payer is not part of the key: it is the payer of the transaction at the consensus timestamp.
     */
    private record BalancesKey(Set<Long> accountIds, long consensusTimestamp) {}

    private record EntitiesKey(Set<Long> accountIds, long timestamp, boolean excludeDeleted) {}

    /**
     * Loads the snapshot of the touched accounts of the context. The touched accounts created by the preceding child
     * records of the transaction are marked as created first, and in diff mode the accounts created by its following
     * child records are added to the touched accounts as well.
     */
    PrestateSnapshot load(final PrestateContext prestateContext) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        final boolean diffMode = prestateContext.getPrestateRequest().diffMode();
        final var createdIds = new HashSet<>(prestateContext.getCreatedIds());
        final var followingCreates = addChildCreates(createdIds, prestateContext, diffMode);
        // The ids are part of the cache keys below, so they must not change afterwards
        final var accountIds = Set.copyOf(prestateContext.getAccounts());

        final var preEntities = loadEntities(accountIds, consensusTimestamp - 1, true);
        final var balances = loadBalances(accountIds, consensusTimestamp, prestateContext.getPayerAccountId());
        if (!diffMode) {
            // As in Geth and Reth, an account that does not exist before the transaction has no pre state to report
            return new PrestateSnapshot(balances, createdIds, Map.of(), preEntities);
        }

        // The post-transaction states are only needed to emit created accounts and to detect deletions in diff mode
        final var postEntities = loadEntities(accountIds, consensusTimestamp, false);
        addCreatedAtTimestamp(createdIds, postEntities, consensusTimestamp);
        addCreatedByFollowingChildren(followingCreates, createdIds, postEntities, consensusTimestamp);
        if (followingCreates.isEmpty()) {
            return new PrestateSnapshot(balances, createdIds, postEntities, preEntities);
        }

        // The accounts and contracts created by following child records do not exist yet at the transaction's
        // consensus timestamp, so their states are loaded as of the latest timestamp recorded for them. Their balances
        // need no extra lookup, since the post balances already apply the transfers of the following child records.
        final long lastCreateTimestamp = Collections.max(followingCreates.values());
        final var followingIds = Set.copyOf(followingCreates.keySet());
        return new PrestateSnapshot(
                balances,
                createdIds,
                merge(postEntities, loadEntities(followingIds, lastCreateTimestamp, false)),
                preEntities);
    }

    /**
     * Marks the entities created by the transaction's preceding and following child records as created.
     *
     * <p>An account created by a preceding child record, such as a hollow account auto-created before the transaction
     * executes, already exists at the timestamp of the pre state, so without being marked it would be reported as an
     * existing account in both modes. Without diff mode it only matters for the accounts that are touched anyway, since
     * a created account has no pre state to report.
     *
     * <p>In diff mode the created accounts are also added to the touched accounts, since accounts created by following
     * child records, e.g. by an EVM lazy create that targets an EVM address, are referenced by no other record of the
     * transaction.
     *
     * @return the consensus timestamp of the creation of each touched account created by a following child record,
     *     whose state does not exist yet at the transaction's consensus timestamp
     */
    private Map<Long, Long> addChildCreates(
            final Set<Long> createdIds, final PrestateContext prestateContext, final boolean diffMode) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        // The same window in both modes, so that both share the cached lookup
        final var childCreates = transactionRepository.findChildCryptoCreates(
                consensusTimestamp,
                consensusTimestamp - MAX_PRECEDING_CHILD_RECORDS,
                consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                EntityId.of(prestateContext.getPayerAccountId()));
        final var followingCreates = new HashMap<Long, Long>();
        for (final var childCreate : childCreates) {
            final long entityId = childCreate.entityId().getId();
            if (diffMode) {
                prestateContext.addAccount(entityId);
            }
            if (!prestateContext.getAccounts().contains(entityId)) {
                continue;
            }

            createdIds.add(entityId);
            if (diffMode && childCreate.consensusTimestamp() > consensusTimestamp) {
                followingCreates.put(entityId, childCreate.consensusTimestamp());
            }
        }
        return followingCreates;
    }

    /**
     * Marks the entities created by the transaction's own record. Consensus timestamps are unique per record, so an
     * entity created at the transaction's consensus timestamp was created by it.
     */
    private static void addCreatedAtTimestamp(
            final Set<Long> createdIds, final Map<Long, PrestateEntity> entities, final long consensusTimestamp) {
        for (final var entry : entities.entrySet()) {
            if (entry.getValue().createdTimestamp() == consensusTimestamp) {
                createdIds.add(entry.getKey());
            }
        }
    }

    /**
     * Schedules the created entities that have no state at the transaction's consensus timestamp to be loaded as of
     * the end of the window of following child records. The entity of a contract created by a ContractCall or an
     * EthereumTransaction comes from a following child ContractCreate record, so its state only starts at that
     * record's consensus timestamp.
     */
    private static void addCreatedByFollowingChildren(
            final Map<Long, Long> followingCreates,
            final Set<Long> createdIds,
            final Map<Long, PrestateEntity> postEntities,
            final long consensusTimestamp) {
        final long lastChildTimestamp = consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS;
        for (final var createdId : createdIds) {
            if (!postEntities.containsKey(createdId)) {
                followingCreates.putIfAbsent(createdId, lastChildTimestamp);
            }
        }
    }

    /**
     * Loads the balances of the accounts right before the transaction and right after it and its following child
     * records, whose transfers, such as those of an EVM lazy create, debit existing accounts as well as credit the
     * accounts they create.
     */
    private Map<Long, Balance> loadBalances(
            final Set<Long> accountIds, final long consensusTimestamp, final long payerAccountId) {
        final var cache = Objects.requireNonNull(
                prestateCacheManager.getCache(CACHE_NAME_ACCOUNT_BALANCE), CACHE_NAME_ACCOUNT_BALANCE);
        final var balances = cache.get(
                new BalancesKey(accountIds, consensusTimestamp),
                () -> queryBalances(accountIds, consensusTimestamp, payerAccountId));
        return Objects.requireNonNull(balances);
    }

    /**
     * Loads the account and contract states as of the timestamp by ID, skipping other entity types (e.g. token, topic
     * or schedule call targets) and, optionally, deleted states.
     */
    private Map<Long, PrestateEntity> loadEntities(
            final Set<Long> accountIds, final long timestamp, final boolean excludeDeleted) {
        final var cache = Objects.requireNonNull(prestateCacheManager.getCache(CACHE_NAME_ENTITY), CACHE_NAME_ENTITY);
        final var entities = cache.get(
                new EntitiesKey(accountIds, timestamp, excludeDeleted),
                () -> queryEntities(accountIds, timestamp, excludeDeleted));
        return Objects.requireNonNull(entities);
    }

    private static <V> Map<Long, V> merge(final Map<Long, V> first, final Map<Long, V> second) {
        if (second.isEmpty()) {
            return first;
        }

        final var merged = HashMap.<Long, V>newHashMap(first.size() + second.size());
        merged.putAll(first);
        merged.putAll(second);
        return merged;
    }

    private Map<Long, Balance> queryBalances(
            final Set<Long> accountIds, final long consensusTimestamp, final long payerAccountId) {
        // Sorted, so that the same accounts always result in the same query
        final var sortedAccountIds = accountIds.toArray(Long[]::new);
        Arrays.sort(sortedAccountIds);
        final var rows = accountBalanceRepository.findBalancesAroundTimestamp(
                sortedAccountIds,
                consensusTimestamp,
                consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                payerAccountId,
                systemEntity.treasuryAccount().getId());
        final var balances = HashMap.<Long, Balance>newHashMap(rows.size());
        for (final var row : rows) {
            balances.put(
                    ((Number) row[0]).longValue(),
                    new Balance(((Number) row[1]).longValue(), ((Number) row[2]).longValue()));
        }
        return Map.copyOf(balances);
    }

    private Map<Long, PrestateEntity> queryEntities(
            final Set<Long> accountIds, final long timestamp, final boolean excludeDeleted) {
        final List<Object[]> rows = entityRepository.findStatesByIdsAndTimestamp(accountIds, timestamp);
        final var entities = HashMap.<Long, PrestateEntity>newHashMap(rows.size());
        for (final var row : rows) {
            final var type = EntityType.valueOf((String) row[1]);
            if (type != ACCOUNT && type != CONTRACT) {
                continue;
            }

            final boolean deleted = Boolean.TRUE.equals(row[2]);
            if (excludeDeleted && deleted) {
                continue;
            }

            final var id = (Long) row[0];
            final var createdTimestamp = (Long) row[5];
            final var ethereumNonce = (Long) row[7];
            entities.put(
                    id,
                    new PrestateEntity(
                            id,
                            type,
                            deleted,
                            (byte[]) row[3],
                            (byte[]) row[4],
                            createdTimestamp != null ? createdTimestamp : 0L,
                            (Long) row[6],
                            ethereumNonce != null ? ethereumNonce : 0L));
        }
        return Map.copyOf(entities);
    }
}

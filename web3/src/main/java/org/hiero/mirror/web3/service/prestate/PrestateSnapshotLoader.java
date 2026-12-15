// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;

import jakarta.inject.Named;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.repository.AccountBalanceRepository;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.jspecify.annotations.NullMarked;

/**
 * Loads the state of the touched accounts and contracts around a transaction, and works out which of them the
 * transaction and its child records created.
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
     * Preceding child records of a transaction, such as hollow account creations, use the consensus timestamps
     * {@code parent - 1}, {@code parent - 2}, ... up to the network's {@code maxPrecedingRecords}, which is 3.
     */
    private static final long MAX_PRECEDING_CHILD_RECORDS = 3L;

    private final AccountBalanceRepository accountBalanceRepository;
    private final EntityRepository entityRepository;
    private final SystemEntity systemEntity;
    private final TransactionRepository transactionRepository;

    /**
     * Whether the entity was created in the window of the preceding child records of the transaction at
     * {@code consensusTimestamp}.
     */
    static boolean isCreatedInPrecedingWindow(final Entity entity, final long consensusTimestamp) {
        final var createdTimestamp = entity.getCreatedTimestamp();
        return createdTimestamp != null
                && createdTimestamp >= consensusTimestamp - MAX_PRECEDING_CHILD_RECORDS
                && createdTimestamp < consensusTimestamp;
    }

    /**
     * Loads the snapshot of the touched accounts of the context. In diff mode the accounts created by the child records
     * of the transaction are added to the touched accounts first.
     */
    PrestateSnapshot load(final PrestateContext prestateContext) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        final boolean diffMode = prestateContext.getPrestateRequest().diffMode();
        final var createdIds = new HashSet<>(prestateContext.getCreatedIds());
        final var followingCreates = diffMode ? addChildCreates(createdIds, prestateContext) : Map.<Long, Long>of();
        // The ids are part of the cache keys below, so they must not change afterwards
        final var accountIds = Set.copyOf(prestateContext.getAccounts());

        final var preEntities = loadEntities(accountIds, consensusTimestamp - 1, true);
        // The post-transaction states are only needed to emit created accounts and to detect deletions in diff mode
        final var postEntities =
                diffMode ? loadEntities(accountIds, consensusTimestamp, false) : Map.<Long, Entity>of();
        final var balances = loadBalances(accountIds, consensusTimestamp);

        if (diffMode) {
            addCreatedAtTimestamp(createdIds, postEntities, consensusTimestamp);
            addCreatedByFollowingChildren(followingCreates, createdIds, postEntities, consensusTimestamp);
            loadFollowingCreates(followingCreates, postEntities, balances);
        } else {
            addCreatedByPrecedingChildren(createdIds, preEntities, prestateContext);
        }
        return new PrestateSnapshot(balances, createdIds, postEntities, preEntities);
    }

    /**
     * Adds the entities created by the transaction's preceding and following child records to the touched accounts and
     * marks them as created. Accounts created by following child records, e.g. by an EVM lazy create that targets an
     * EVM address, are referenced by no other record of the transaction, so the child records are always loaded in diff
     * mode.
     *
     * @return the consensus timestamp of the creation of each touched account created by a following child record
     */
    private Map<Long, Long> addChildCreates(final Set<Long> createdIds, final PrestateContext prestateContext) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        final var childCreates = transactionRepository.findChildCryptoCreates(
                consensusTimestamp,
                consensusTimestamp - MAX_PRECEDING_CHILD_RECORDS,
                consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                EntityId.of(prestateContext.getPayerAccountId()));
        final var followingCreates = new HashMap<Long, Long>();
        for (final var childCreate : childCreates) {
            final long entityId = childCreate.entityId().getId();
            prestateContext.addAccount(entityId);
            if (!prestateContext.getAccounts().contains(entityId)) {
                continue;
            }

            createdIds.add(entityId);
            if (childCreate.consensusTimestamp() > consensusTimestamp) {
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
            final Set<Long> createdIds, final Map<Long, Entity> entities, final long consensusTimestamp) {
        for (final var entity : entities.values()) {
            final var createdTimestamp = entity.getCreatedTimestamp();
            if (createdTimestamp != null && createdTimestamp == consensusTimestamp) {
                createdIds.add(entity.getId());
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
            final Map<Long, Entity> postEntities,
            final long consensusTimestamp) {
        final long lastChildTimestamp = consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS;
        for (final var createdId : createdIds) {
            if (!postEntities.containsKey(createdId)) {
                followingCreates.putIfAbsent(createdId, lastChildTimestamp);
            }
        }
    }

    /**
     * Marks the entities created by the transaction's preceding child records, e.g. a hollow account created by a lazy
     * create, which exist at {@code ts - 1} but did not exist before the transaction. An entity created right before
     * the transaction may also have been created by another transaction, so the creation is only confirmed against the
     * child records of this transaction, and only when a loaded entity was created in the window of preceding records.
     * Used without diff mode only, since diff mode loads every child creation in {@link #addChildCreates}.
     */
    private void addCreatedByPrecedingChildren(
            final Set<Long> createdIds, final Map<Long, Entity> preEntities, final PrestateContext prestateContext) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        if (!hasCreatedInPrecedingWindow(preEntities, consensusTimestamp)) {
            return;
        }

        final var childCreates = transactionRepository.findChildCryptoCreates(
                consensusTimestamp,
                consensusTimestamp - MAX_PRECEDING_CHILD_RECORDS,
                consensusTimestamp - 1,
                EntityId.of(prestateContext.getPayerAccountId()));
        for (final var childCreate : childCreates) {
            createdIds.add(childCreate.entityId().getId());
        }
    }

    private static boolean hasCreatedInPrecedingWindow(
            final Map<Long, Entity> entities, final long consensusTimestamp) {
        for (final var entity : entities.values()) {
            if (isCreatedInPrecedingWindow(entity, consensusTimestamp)) {
                return true;
            }
        }
        return false;
    }

    private Map<Long, Balance> loadBalances(final Set<Long> accountIds, final long consensusTimestamp) {
        final long treasuryAccountId = systemEntity.treasuryAccount().getId();
        // Sorted, so that the same accounts always map to the same cache key
        final var sortedAccountIds = accountIds.toArray(Long[]::new);
        Arrays.sort(sortedAccountIds);
        final var rows = accountBalanceRepository.findBalancesAroundTimestamp(
                sortedAccountIds, consensusTimestamp, treasuryAccountId);
        final var balances = HashMap.<Long, Balance>newHashMap(rows.size());
        for (final var row : rows) {
            balances.put(
                    ((Number) row[0]).longValue(),
                    new Balance(((Number) row[1]).longValue(), ((Number) row[2]).longValue()));
        }
        return balances;
    }

    /**
     * Loads the account and contract states as of the timestamp by ID, skipping other entity types (e.g. token call
     * targets) and, optionally, deleted states.
     */
    private Map<Long, Entity> loadEntities(
            final Set<Long> accountIds, final long timestamp, final boolean excludeDeleted) {
        final var entities = entityRepository.findByIdsAndTimestamp(accountIds, timestamp);
        final var entityById = HashMap.<Long, Entity>newHashMap(entities.size());
        for (final var entity : entities) {
            if (entity.getType() != ACCOUNT && entity.getType() != CONTRACT) {
                continue;
            }
            if (excludeDeleted && Boolean.TRUE.equals(entity.getDeleted())) {
                continue;
            }
            entityById.put(entity.getId(), entity);
        }
        return entityById;
    }

    /**
     * Loads the state and balance of the accounts and contracts created by following child records, which do not exist
     * yet at the transaction's consensus timestamp, as of the latest timestamp recorded for them.
     */
    private void loadFollowingCreates(
            final Map<Long, Long> followingCreates,
            final Map<Long, Entity> postEntities,
            final Map<Long, Balance> balances) {
        if (followingCreates.isEmpty()) {
            return;
        }

        final long lastCreateTimestamp = Collections.max(followingCreates.values());
        final var ids = Set.copyOf(followingCreates.keySet());
        postEntities.putAll(loadEntities(ids, lastCreateTimestamp, false));
        balances.putAll(loadBalances(ids, lastCreateTimestamp));
    }
}

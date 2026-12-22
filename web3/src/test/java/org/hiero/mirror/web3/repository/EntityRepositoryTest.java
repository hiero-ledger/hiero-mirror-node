// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_ENTITY;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_SYSTEM_ACCOUNT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.collect.Range;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.AbstractEntity;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityHistory;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.ContextExtension;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.repository.properties.CacheProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;

@ExtendWith(ContextExtension.class)
@RequiredArgsConstructor
class EntityRepositoryTest extends Web3IntegrationTest {

    private final CacheProperties cacheProperties;

    private final EntityRepository entityRepository;

    @Qualifier(CACHE_MANAGER_ENTITY)
    private final CacheManager entityCacheManager;

    @Qualifier(CACHE_MANAGER_SYSTEM_ACCOUNT)
    private final CacheManager systemAccountCacheManager;

    @Test
    void findByIdAndDeletedIsFalseSuccessfulCall() {
        final var entity = domainBuilder.entity(-2, domainBuilder.timestamp()).persist();
        assertThat(entityRepository.findByIdAndDeletedIsFalse(-2L)).contains(entity);
    }

    @Test
    void findAllByIdReturnsDeleted() {
        final var entity = domainBuilder
                .entity(nonZeroShardRealmId(), domainBuilder.timestamp())
                .customize(e -> customize(e.deleted(true)))
                .persist();

        assertThat(entityRepository.findAllById(List.of(entity.getId()))).containsExactly(entity);
    }

    @Test
    void findByIdAndDeletedIsFalseFailCall() {
        final var entity = persistEntity();
        long id = entity.getId();
        assertThat(entityRepository.findByIdAndDeletedIsFalse(++id)).isEmpty();
    }

    @Test
    void findByIdAndDeletedTrueCall() {
        final var entity = persistEntityDeleted();
        assertThat(entityRepository.findByIdAndDeletedIsFalse(entity.getId())).isEmpty();
    }

    @Test
    void findByEvmAddressAndDeletedIsFalseSuccessfulCall() {
        final var entity1 = persistEntity();
        final var entity2 = persistEntity();
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(entity1.getEvmAddress()))
                .contains(entity1);

        // Validate entity1 is cached and entity2 can't be found since it's not cached
        entityRepository.deleteAll();
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(entity1.getEvmAddress()))
                .contains(entity1);
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(entity2.getEvmAddress()))
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndDeletedIsFalseFailCall() {
        persistEntity();

        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(new byte[32]))
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndDeletedTrueCall() {
        final var entity = persistEntityDeleted();
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(entity.getEvmAddress()))
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndDeletedNullCall() {
        final var entity =
                domainBuilder.entity().customize(e -> e.deleted(null)).persist();
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(entity.getEvmAddress()))
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndTimestampRangeLessThanBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() + 1))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndTimestampRangeLessThanBlockTimestampAndDeletedTrueCall() {
        final var entity = persistEntityDeleted();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() + 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByEvmAddressAndTimestampRangeAndDeletedTrueCall() {
        final var entityHistory = persistEntityHistoryWithDeleted();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entityHistory.getEvmAddress(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByEvmAddressAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalse() {
        final var entityHistory = persistEntityHistory();
        final var entity = persistEntityHistoryWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findEntityByEvmAddressAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalse() {
        final var entityHistory = persistEntityHistory();

        // Both entity and entity history will be queried in union but entity record is the latest valid
        final var entity = persistEntityWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findHistoricalEntityByEvmAddressAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalse() {
        final var entity = persistEntity();
        // Both entity and entity history will be queried in union but entity history record is the latest valid
        final var entityHistory = persistEntityHistoryWithId(entity.getId());

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(
                        entity.getEvmAddress(), entityHistory.getTimestampLower()))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findHistoricalEntityByEvmAddressBeforeCurrentRevision() {
        final var entityHistory = domainBuilder
                .entityHistory()
                .customize(e -> e.ethereumNonce(1L).timestampRange(Range.closedOpen(100L, 200L)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(entityHistory.getId())
                        .createdTimestamp(100L)
                        .ethereumNonce(2L)
                        .evmAddress(entityHistory.getEvmAddress())
                        .timestampRange(Range.atLeast(200L)))
                .persist();

        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(entityHistory.getEvmAddress(), 150L))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findByIdAndTimestampRangeLessThanBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByIdAndTimestamp(entity.getId(), entity.getTimestampLower() + 1))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByIdAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByIdAndTimestamp(entity.getId(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByIdAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByIdAndTimestamp(entity.getId(), entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findByIdAndTimestampRangeAndDeletedTrueCall() {
        final var entity = persistEntityDeleted();

        assertThat(entityRepository.findActiveByIdAndTimestamp(entity.getId(), entity.getTimestampLower()))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByIdAndTimestampRangeLessThanBlockTimestampAndDeletedIsFalseCall() {
        final var entityHistory = persistEntityHistory();

        // persist older entity in entity history
        domainBuilder
                .entityHistory()
                .customize(e -> e.timestampRange(
                        Range.closedOpen(entityHistory.getTimestampLower() - 10, entityHistory.getTimestampLower())))
                .persist();

        // verify that we get the latest valid entity from entity history
        assertThat(entityRepository.findActiveByIdAndTimestamp(
                        entityHistory.getId(), entityHistory.getTimestampLower() + 1))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findHistoricalEntityByIdAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCall() {
        final var entityHistory = persistEntityHistory();

        assertThat(entityRepository.findActiveByIdAndTimestamp(
                        entityHistory.getId(), entityHistory.getTimestampLower()))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findHistoricalEntityByIdAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCall() {
        final var entityHistory = persistEntityHistory();

        assertThat(entityRepository.findActiveByIdAndTimestamp(
                        entityHistory.getId(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByIdAndTimestampRangeAndDeletedTrueCall() {
        final var entityHistory = persistEntityHistoryWithDeleted();

        assertThat(entityRepository.findActiveByIdAndTimestamp(
                        entityHistory.getId(), entityHistory.getCreatedTimestamp()))
                .isEmpty();
    }

    @Test
    void findStatesByIdsAndTimestampReturnsRequestedCurrentEntities() {
        final var entity1 = persistEntity();
        final var entity2 = persistEntity();
        persistEntity();
        final long blockTimestamp = Math.max(entity1.getTimestampLower(), entity2.getTimestampLower()) + 1;

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entity1.getId(), entity2.getId()}, blockTimestamp))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactlyInAnyOrder(stateRow(entity1), stateRow(entity2));
    }

    @Test
    void findStatesByIdsAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entity.getId()}, entity.getTimestampLower()))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(stateRow(entity));
    }

    @Test
    void findStatesByIdsAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCall() {
        final var entity = persistEntity();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entity.getId()}, entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findStatesByIdsAndTimestampRangeAndDeletedTrueReturnsDeletedState() {
        final var entity = persistEntityDeleted();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entity.getId()}, entity.getTimestampLower()))
                .singleElement()
                .extracting(PrestateEntity::deleted)
                .isEqualTo(true);
    }

    @Test
    void findHistoricalEntitiesByIdsAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCall() {
        final var entityHistory = persistEntityHistory();
        persistCurrentStateAfter(entityHistory);

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entityHistory.getId()}, entityHistory.getTimestampLower()))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(stateRow(entityHistory));
    }

    @Test
    void findHistoricalEntitiesByIdsAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCall() {
        final var entityHistory = persistEntityHistory();
        persistCurrentStateAfter(entityHistory);

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entityHistory.getId()}, entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntitiesByIdsAndTimestampRangeAndDeletedTrueReturnsDeletedState() {
        final var entityHistory = persistEntityHistoryWithDeleted();
        persistCurrentStateAfter(entityHistory);

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {entityHistory.getId()}, entityHistory.getTimestampLower()))
                .singleElement()
                .extracting(PrestateEntity::deleted)
                .isEqualTo(true);
    }

    @Test
    void findStatesByIdsAndTimestampReturnsNewestRowWhenBothEntityAndHistoryExist() {
        // Persist an entity_history row followed by a current entity row for the same id. The query must return
        // one row per id (the newest active version), i.e. the current entity — not the older history record.
        final var entityId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var midTimestamp = createdTimestamp + 50;

        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(createdTimestamp, midTimestamp)))
                .persist();
        final var current = domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).timestampRange(Range.atLeast(midTimestamp)))
                .persist();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(new Long[] {entityId.getId()}, midTimestamp + 100))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(stateRow(current));
    }

    @Test
    void findStatesByIdsAndTimestampReturnsAtMostOneRowPerIdAcrossMultipleHistories() {
        // Multiple history rows plus a current row all matching the requested block timestamp must collapse to
        // a single (newest) result per id.
        final var entityId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var midTimestamp1 = createdTimestamp + 25;
        final var midTimestamp2 = createdTimestamp + 50;

        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(createdTimestamp, midTimestamp1)))
                .persist();
        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(midTimestamp1, midTimestamp2)))
                .persist();
        domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).timestampRange(Range.atLeast(midTimestamp2)))
                .persist();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(new Long[] {entityId.getId()}, midTimestamp2 + 10))
                .hasSize(1);
    }

    @Test
    void findStatesByIdsAndTimestampReturnsHistoryStateContainingTimestampForEachId() {
        // The state of each ID comes from the latest history row that starts at or before the timestamp, or from the
        // current row, and an ID created after the timestamp has no state
        final var historicalId = domainBuilder.entityId();
        final var currentId = domainBuilder.entityId();
        final var laterId = domainBuilder.entityId();
        final long start = domainBuilder.timestamp();
        final long timestamp = start + 30;

        domainBuilder
                .entityHistory(historicalId, start)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(start, start + 20)))
                .persist();
        final var middle = domainBuilder
                .entityHistory(historicalId, start)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(start + 20, start + 40)))
                .persist();
        domainBuilder
                .entityHistory(historicalId, start)
                .customize(e -> e.deleted(false).timestampRange(Range.closedOpen(start + 40, start + 60)))
                .persist();
        domainBuilder
                .entity(historicalId, start)
                .customize(e -> e.deleted(false).timestampRange(Range.atLeast(start + 60)))
                .persist();
        final var current = domainBuilder
                .entity(currentId, start)
                .customize(e -> e.deleted(false).timestampRange(Range.atLeast(start + 10)))
                .persist();
        domainBuilder
                .entity(laterId, start + 50)
                .customize(e -> e.deleted(false).timestampRange(Range.atLeast(start + 50)))
                .persist();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(
                        new Long[] {historicalId.getId(), currentId.getId(), laterId.getId()}, timestamp))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactlyInAnyOrder(stateRow(middle), stateRow(current));
    }

    @Test
    void findStatesByIdsAndTimestampReturnsDeletedStateAfterDeletion() {
        final long aliveStart = domainBuilder.timestamp();
        final long deleteTimestamp = aliveStart + 100L;
        final long id = domainBuilder.entityId().getId();

        final var entityHistory = domainBuilder
                .entityHistory()
                .customize(e -> e.id(id).deleted(false).timestampRange(Range.closedOpen(aliveStart, deleteTimestamp)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(id).deleted(true).timestampRange(Range.atLeast(deleteTimestamp)))
                .persist();

        assertThat(entityRepository.findStatesByIdsAndTimestamp(new Long[] {id}, aliveStart))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(stateRow(entityHistory));

        assertThat(entityRepository.findStatesByIdsAndTimestamp(new Long[] {id}, deleteTimestamp))
                .singleElement()
                .extracting(PrestateEntity::deleted)
                .isEqualTo(true);
        assertThat(entityRepository.findStatesByIdsAndTimestamp(new Long[] {id}, deleteTimestamp + 50L))
                .singleElement()
                .extracting(PrestateEntity::deleted)
                .isEqualTo(true);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampReturnsRequestedCurrentEntities() {
        final var entityByEvmAddress = persistEntity();
        final var entityByAlias = persistEntity();
        persistEntity();
        final long blockTimestamp =
                Math.max(entityByEvmAddress.getTimestampLower(), entityByAlias.getTimestampLower()) + 1;

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entityByEvmAddress.getEvmAddress(), entityByAlias.getAlias()), blockTimestamp))
                .containsExactlyInAnyOrder(entityByEvmAddress, entityByAlias);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampRangeEqualToBlockTimestamp() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entity.getEvmAddress()), entity.getTimestampLower()))
                .containsExactly(entity);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampRangeGreaterThanBlockTimestamp() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entity.getEvmAddress(), entity.getAlias()), entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampOmitsDeletedAndUnknownAddresses() {
        final var active = persistEntity();
        final var deleted = persistEntityDeleted();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(active.getEvmAddress(), deleted.getAlias(), domainBuilder.evmAddress()),
                        Math.max(active.getTimestampLower(), deleted.getTimestampLower()) + 1))
                .containsExactly(active);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampReturnsHistoricalEntity() {
        final var entity = persistEntity();
        final var entityHistory = persistEntityHistoryWithId(entity.getId());

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entity.getAlias()), entityHistory.getTimestampLower()))
                .singleElement()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampReturnsNewestRowWhenBothEntityAndHistoryExist() {
        final var entityId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var midTimestamp = createdTimestamp + 50;
        final var evmAddress = domainBuilder.evmAddress();

        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false)
                        .evmAddress(evmAddress)
                        .timestampRange(Range.closedOpen(createdTimestamp, midTimestamp)))
                .persist();
        final var current = domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).evmAddress(evmAddress).timestampRange(Range.atLeast(midTimestamp)))
                .persist();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(evmAddress), midTimestamp + 100))
                .singleElement()
                .usingRecursiveComparison()
                .isEqualTo(current);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampReturnsAtMostOneRowPerId() {
        final var entityId = domainBuilder.entityId();
        final var createdTimestamp = domainBuilder.timestamp();
        final var midTimestamp1 = createdTimestamp + 25;
        final var midTimestamp2 = createdTimestamp + 50;
        final var evmAddress = domainBuilder.evmAddress();

        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false)
                        .evmAddress(evmAddress)
                        .timestampRange(Range.closedOpen(createdTimestamp, midTimestamp1)))
                .persist();
        domainBuilder
                .entityHistory(entityId, createdTimestamp)
                .customize(e -> e.deleted(false)
                        .evmAddress(evmAddress)
                        .timestampRange(Range.closedOpen(midTimestamp1, midTimestamp2)))
                .persist();
        domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(e -> e.deleted(false).evmAddress(evmAddress).timestampRange(Range.atLeast(midTimestamp2)))
                .persist();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(evmAddress), midTimestamp2 + 10))
                .hasSize(1);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampDeduplicatesAliasAndEvmAddress() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entity.getEvmAddress(), entity.getAlias()), entity.getTimestampLower() + 1))
                .containsExactly(entity);
    }

    @Test
    void findActiveByEvmAddressesOrAliasesAndTimestampOmitsDeletedHistory() {
        final var entityHistory = persistEntityHistoryWithDeleted();
        domainBuilder
                .entity()
                .customize(e -> e.id(entityHistory.getId())
                        .alias(entityHistory.getAlias())
                        .createdTimestamp(entityHistory.getCreatedTimestamp())
                        .deleted(true)
                        .evmAddress(entityHistory.getEvmAddress())
                        .timestampRange(Range.atLeast(entityHistory.getTimestampUpper())))
                .persist();

        assertThat(entityRepository.findActiveByEvmAddressesOrAliasesAndTimestamp(
                        List.of(entityHistory.getAlias()), entityHistory.getTimestampLower()))
                .isEmpty();
    }

    @Test
    void findActiveByIdAndTimestampDeletedAfterBlockNotResurrected() {
        final long aliveStart = domainBuilder.timestamp();
        final long deleteTimestamp = aliveStart + 100L;
        final long id = domainBuilder.entityId().getId();

        // The entity was alive in the past and then deleted at deleteTimestamp.
        final var entityHistory = domainBuilder
                .entityHistory()
                .customize(e -> e.id(id).deleted(false).timestampRange(Range.closedOpen(aliveStart, deleteTimestamp)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(id).deleted(true).timestampRange(Range.atLeast(deleteTimestamp)))
                .persist();

        // Before the deletion the entity resolves to its pre-deletion (alive) state.
        assertThat(entityRepository.findActiveByIdAndTimestamp(id, aliveStart))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);

        // At and after the deletion the entity must not be resurrected from the stale pre-deletion history row.
        assertThat(entityRepository.findActiveByIdAndTimestamp(id, deleteTimestamp))
                .isEmpty();
        assertThat(entityRepository.findActiveByIdAndTimestamp(id, deleteTimestamp + 50L))
                .isEmpty();
    }

    @Test
    void findActiveByIdAndTimestampDeletedInHistoryNotResurrected() {
        // Entity was deleted, then modified again while deleted, so a deleted=true row landed in history.
        final long deleteTimestamp = domainBuilder.timestamp();
        final long modifyTimestamp = deleteTimestamp + 100L;
        final long id = domainBuilder.entityId().getId();

        domainBuilder
                .entityHistory()
                .customize(
                        e -> e.id(id).deleted(true).timestampRange(Range.closedOpen(deleteTimestamp, modifyTimestamp)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(id).deleted(true).timestampRange(Range.atLeast(modifyTimestamp)))
                .persist();

        // A block inside the deleted history interval must resolve to absent.
        assertThat(entityRepository.findActiveByIdAndTimestamp(id, deleteTimestamp + 50L))
                .isEmpty();
    }

    @Test
    void findActiveByEvmAddressAndTimestampDeletedAfterBlockNotResurrected() {
        final long aliveStart = domainBuilder.timestamp();
        final long deleteTimestamp = aliveStart + 100L;
        final long id = domainBuilder.entityId().getId();
        final byte[] evmAddress = domainBuilder.evmAddress();

        final var entityHistory = domainBuilder
                .entityHistory()
                .customize(e -> e.id(id)
                        .evmAddress(evmAddress)
                        .createdTimestamp(aliveStart)
                        .deleted(false)
                        .timestampRange(Range.closedOpen(aliveStart, deleteTimestamp)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(id)
                        .evmAddress(evmAddress)
                        .createdTimestamp(aliveStart)
                        .deleted(true)
                        .timestampRange(Range.atLeast(deleteTimestamp)))
                .persist();

        // Before the deletion the entity resolves to its pre-deletion (alive) state.
        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(evmAddress, aliveStart))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);

        // At and after the deletion the entity must not be resurrected from the stale pre-deletion history row.
        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(evmAddress, deleteTimestamp))
                .isEmpty();
        assertThat(entityRepository.findActiveByEvmAddressAndTimestamp(evmAddress, deleteTimestamp + 50L))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasSuccessWithAlias() {
        final var alias = domainBuilder.key();
        final var entity = domainBuilder.entity().customize(e -> e.alias(alias)).persist();
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(alias))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasSuccessWithEvmAddress() {
        final var evmAddress = domainBuilder.evmAddress();
        final var entity =
                domainBuilder.entity().customize(e -> e.evmAddress(evmAddress)).persist();
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(evmAddress))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasReturnsEmptyWhenDeletedIsTrueWithAlias() {
        final var alias = domainBuilder.key();
        domainBuilder.entity().customize(e -> e.alias(alias).deleted(true)).persist();
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(alias))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasReturnsEmptyWhenDeletedIsTrueWithEvmAddress() {
        final var evmAddress = domainBuilder.evmAddress();
        domainBuilder
                .entity()
                .customize(e -> e.evmAddress(evmAddress).deleted(true))
                .persist();
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(evmAddress))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeLessThanBlockTimestampAndDeletedIsFalseCallWithAlias() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entity.getTimestampLower() + 1))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeLessThanBlockTimestampAndDeletedIsFalseCallWithEvmAddress() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() + 1))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCallWithAlias() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseCallWithEvmAddress() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCallWithAlias() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseCallWithEvmAddress() {
        final var entity = persistEntity();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeLessThanBlockTimestampAndDeletedTrueCallWithAlias() {
        final var entity = persistEntityDeleted();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entity.getTimestampLower() + 1))
                .isEmpty();
    }

    @Test
    void findByEvmAddressOrAliasAndTimestampRangeLessThanBlockTimestampAndDeletedTrueCallWithEvmAddress() {
        final var entity = persistEntityDeleted();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower() + 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeAndDeletedTrueCallWithAlias() {
        final var entityHistory = persistEntityHistoryWithDeleted();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entityHistory.getAlias(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeAndDeletedTrueCallWithEvmAddress() {
        final var entityHistory = persistEntityHistoryWithDeleted();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entityHistory.getEvmAddress(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseWithAlias() {
        final var entityHistory = persistEntityHistory();
        final var entity = persistEntityWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void
            findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeGreaterThanBlockTimestampAndDeletedIsFalseWithEvmAddress() {
        final var entityHistory = persistEntityHistory();
        final var entity = persistEntityWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entityHistory.getTimestampLower() - 1))
                .isEmpty();
    }

    @Test
    void findEntityByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseWithAlias() {
        final var entityHistory = persistEntityHistory();

        // Both entity and entity history will be queried in union but entity record is the latest valid
        final var entity = persistEntityWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findEntityByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseWithEvmAddress() {
        final var entityHistory = persistEntityHistory();

        // Both entity and entity history will be queried in union but entity record is the latest valid
        final var entity = persistEntityWithId(entityHistory.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entity.getTimestampLower()))
                .get()
                .isEqualTo(entity);
    }

    @Test
    void findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseWithAlias() {
        final var entity = persistEntity();
        // Both entity and entity history will be queried in union but entity history record is the latest valid
        final var entityHistory = persistEntityHistoryWithId(entity.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getAlias(), entityHistory.getTimestampLower()))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void
            findHistoricalEntityByEvmAddressOrAliasAndTimestampRangeEqualToBlockTimestampAndDeletedIsFalseWithEvmAddress() {
        final var entity = persistEntity();
        // Both entity and entity history will be queried in union but entity history record is the latest valid
        final var entityHistory = persistEntityHistoryWithId(entity.getId());

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(
                        entity.getEvmAddress(), entityHistory.getTimestampLower()))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findHistoricalEntityByAliasBeforeCurrentRevision() {
        final var entityHistory = domainBuilder
                .entityHistory()
                .customize(e -> e.ethereumNonce(1L).timestampRange(Range.closedOpen(100L, 200L)))
                .persist();
        domainBuilder
                .entity()
                .customize(e -> e.id(entityHistory.getId())
                        .alias(entityHistory.getAlias())
                        .createdTimestamp(100L)
                        .ethereumNonce(2L)
                        .timestampRange(Range.atLeast(200L)))
                .persist();

        assertThat(entityRepository.findActiveByEvmAddressOrAliasAndTimestamp(entityHistory.getAlias(), 150L))
                .get()
                .usingRecursiveComparison()
                .isEqualTo(entityHistory);
    }

    @Test
    void findMaxIdEmptyDb() {
        assertThat(entityRepository.findMaxId()).isNull();
    }

    @Test
    void findMaxId() {
        final long lastId = 1111;
        domainBuilder.entity().customize(e -> e.id(lastId)).persist();
        assertThat(entityRepository.findMaxId()).isEqualTo(lastId);
    }

    @Test
    void findByIdAndDeletedIsFalseWhenSystemAccountIsCachedInBothCaches() {
        final var systemEntity =
                domainBuilder.entity().customize(e -> e.id(777L)).persist();
        ContractCallContext.get().setBalanceCall(false);

        assertThat(entityRepository.findByIdAndDeletedIsFalse(systemEntity.getId()))
                .contains(systemEntity);

        entityRepository.delete(systemEntity);
        invalidateCache();

        assertThat(entityRepository.findByIdAndDeletedIsFalse(systemEntity.getId()))
                .as("Entity should be found in the system account cache after clearing the regular cache")
                .contains(systemEntity);
    }

    @Test
    void findByIdAndDeletedIsFalseWhenSystemAccountIsCachedOnlyInEntityCacheOnBalanceCall() {
        final var systemEntity =
                domainBuilder.entity().customize(e -> e.id(777L)).persist();
        ContractCallContext.get().setBalanceCall(true);

        assertThat(entityRepository.findByIdAndDeletedIsFalse(systemEntity.getId()))
                .contains(systemEntity);

        entityRepository.delete(systemEntity);
        invalidateCache();

        assertThat(entityRepository.findByIdAndDeletedIsFalse(systemEntity.getId()))
                .as("Entity should NOT be found after clearing the regular cache")
                .isEmpty();
    }

    @ParameterizedTest()
    @ValueSource(booleans = {true, false})
    void findByIdAndDeletedIsFalseWhenRegularAccountIsCachedOnlyInEntityCache(boolean isBalanceCall) {
        final var regularEntity =
                domainBuilder.entity().customize(e -> e.id(2000L)).persist();
        ContractCallContext.get().setBalanceCall(isBalanceCall);

        assertThat(entityRepository.findByIdAndDeletedIsFalse(regularEntity.getId()))
                .contains(regularEntity);

        entityRepository.delete(regularEntity);
        invalidateCache();

        assertThat(entityRepository.findByIdAndDeletedIsFalse(regularEntity.getId()))
                .as("Entity should NOT be found after clearing the regular cache")
                .isEmpty();
    }

    @Test
    void findByEvmAddressAndDeletedIsFalseDoesNotCollideOnArraysHashCode() {
        // These 20-byte addresses collide under the same Arrays hashcode but are not equal.
        final byte[] address1 = new byte[20];
        final byte[] address2 = new byte[20];
        address2[0] = 1;
        address2[1] = -31;

        assertThat(Arrays.hashCode(address1)).isEqualTo(Arrays.hashCode(address2));
        assertThat(Arrays.equals(address1, address2)).isFalse();

        final var entity1 =
                domainBuilder.entity().customize(e -> e.evmAddress(address1)).persist();
        final var entity2 =
                domainBuilder.entity().customize(e -> e.evmAddress(address2)).persist();

        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address1)).contains(entity1);
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address2)).contains(entity2);

        // Removed from DB; both remain independently cached until expireAfterWrite
        entityRepository.deleteAll();
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address1)).contains(entity1);
        assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address2)).contains(entity2);

        await("entityCacheExpired")
                .atMost(entityCacheExpireAfterWrite().multipliedBy(2))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> {
                    assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address1))
                            .isEmpty();
                    assertThat(entityRepository.findByEvmAddressAndDeletedIsFalse(address2))
                            .isEmpty();
                });
    }

    @Test
    void findByEvmAddressOrAliasAndDeletedIsFalseDoesNotCollideOnArraysHashCode() {
        // These 20-byte addresses collide under the same Arrays hashcode but are not equal.
        final byte[] address1 = new byte[20];
        final byte[] address2 = new byte[20];
        address2[0] = 1;
        address2[1] = -31;

        assertThat(Arrays.hashCode(address1)).isEqualTo(Arrays.hashCode(address2));
        assertThat(Arrays.equals(address1, address2)).isFalse();

        final var entity1 =
                domainBuilder.entity().customize(e -> e.evmAddress(address1)).persist();
        final var entity2 =
                domainBuilder.entity().customize(e -> e.evmAddress(address2)).persist();

        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address1))
                .contains(entity1);
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address2))
                .contains(entity2);

        // Removed from DB; both remain independently cached until expireAfterWrite
        entityRepository.deleteAll();
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address1))
                .contains(entity1);
        assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address2))
                .contains(entity2);

        await("entityCacheExpired")
                .atMost(entityCacheExpireAfterWrite().multipliedBy(2))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> {
                    assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address1))
                            .isEmpty();
                    assertThat(entityRepository.findByEvmAddressOrAliasAndDeletedIsFalse(address2))
                            .isEmpty();
                });
    }

    private Duration entityCacheExpireAfterWrite() {
        return Caffeine.from(cacheProperties.getEntity())
                .build()
                .policy()
                .expireAfterWrite()
                .orElseThrow(() -> new IllegalStateException("entity cache missing expireAfterWrite"))
                .getExpiresAfter();
    }

    private void invalidateCache() {
        var cache = Objects.requireNonNull(entityCacheManager.getCache(CACHE_NAME), "Cache should NOT be null");
        cache.invalidate();
    }
    // Method that provides the test data
    private static Stream<Arguments> shardAndRealmData() {
        return Stream.of(Arguments.of(0L, 0L), Arguments.of(1L, 2L));
    }

    // The current row that follows a history row, which every entity with a history has
    private void persistCurrentStateAfter(EntityHistory entityHistory) {
        domainBuilder
                .entity(EntityId.of(entityHistory.getId()), entityHistory.getTimestampUpper())
                .customize(e -> e.timestampRange(Range.atLeast(entityHistory.getTimestampUpper())))
                .persist();
    }

    private Entity persistEntityDeleted() {
        return domainBuilder.entity().customize(e -> e.deleted(true)).persist();
    }

    private Entity persistEntity() {
        return domainBuilder
                .entity(nonZeroShardRealmId(), domainBuilder.timestamp())
                .customize(this::customize)
                .persist();
    }

    private Entity persistEntityWithId(long entityHistoryId) {
        return domainBuilder
                .entity(EntityId.of(entityHistoryId), domainBuilder.timestamp())
                .customize(this::customize)
                .persist();
    }

    private EntityHistory persistEntityHistory() {
        return domainBuilder
                .entityHistory(nonZeroShardRealmId(), domainBuilder.timestamp())
                .customize(this::customize)
                .persist();
    }

    private EntityHistory persistEntityHistoryWithDeleted() {
        return domainBuilder.entityHistory().customize(e -> e.deleted(true)).persist();
    }

    private EntityHistory persistEntityHistoryWithId(long entityId) {
        return domainBuilder
                .entityHistory(EntityId.of(entityId), domainBuilder.timestamp())
                .customize(this::customize)
                .persist();
    }

    // Set the columns DomainBuilder leaves null or false, so a column that silently doesn't map fails the comparison
    private void customize(AbstractEntity.AbstractEntityBuilder<?, ?> builder) {
        builder.declineReward(true).permanentRemoval(true).stakedAccountId(domainBuilder.id());
    }

    // A non-zero shard and realm, so those columns aren't left at 0
    private EntityId nonZeroShardRealmId() {
        return EntityId.of(1L, 2L, domainBuilder.number());
    }

    // The row findStatesByIdsAndTimestamp returns for the entity
    private static PrestateEntity stateRow(AbstractEntity entity) {
        final var createdTimestamp = entity.getCreatedTimestamp();
        final var ethereumNonce = entity.getEthereumNonce();
        return new PrestateEntity(
                entity.getId(),
                entity.getType(),
                Boolean.TRUE.equals(entity.getDeleted()),
                entity.getEvmAddress(),
                entity.getAlias(),
                createdTimestamp != null ? createdTimestamp : 0L,
                entity.getTimestampLower(),
                ethereumNonce != null ? ethereumNonce : 0L);
    }
}

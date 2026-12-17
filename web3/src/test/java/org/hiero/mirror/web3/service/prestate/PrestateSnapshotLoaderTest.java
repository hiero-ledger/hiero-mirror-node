// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.common.domain.entity.EntityType.TOKEN;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.repository.AccountBalanceRepository;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.repository.projections.ChildCryptoCreate;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class PrestateSnapshotLoaderTest {

    private static final long ACCOUNT_1 = 1001L;
    private static final long ACCOUNT_2 = 1002L;
    private static final long ACCOUNT_3 = 1003L;
    private static final long ACCOUNT_4 = 1004L;
    private static final long CONSENSUS_TIMESTAMP = 1_000_000L;
    private static final long CONTRACT_ID = 4001L;
    private static final long FIRST_CHILD_TIMESTAMP = CONSENSUS_TIMESTAMP + 1L;
    private static final long LAST_CHILD_TIMESTAMP = CONSENSUS_TIMESTAMP + 50L;
    private static final long PAYER = 2002L;

    @Mock
    private AccountBalanceRepository accountBalanceRepository;

    @Mock
    private EntityRepository entityRepository;

    private final PrestateProperties prestateProperties = new PrestateProperties();

    private final SystemEntity systemEntity = new SystemEntity(CommonProperties.getInstance());

    @Mock
    private TransactionRepository transactionRepository;

    @Test
    void loadInDiffModeAddsAccountsCreatedByFollowingChildRecords() {
        final var context = context(true, ACCOUNT_1);
        final long lazyCreatedAccount = 3002L;
        final long lazyCreateTimestamp = CONSENSUS_TIMESTAMP + 2L;
        stubChildCreates(
                LAST_CHILD_TIMESTAMP, new ChildCryptoCreate(EntityId.of(lazyCreatedAccount), lazyCreateTimestamp));
        final var accountIds = Set.of(ACCOUNT_1, lazyCreatedAccount);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubEntities(accountIds, CONSENSUS_TIMESTAMP, account(ACCOUNT_1));
        stubBalances(
                CONSENSUS_TIMESTAMP,
                List.<Object[]>of(balanceRow(ACCOUNT_1, 100L, 90L)),
                ACCOUNT_1,
                lazyCreatedAccount);
        stubEntities(
                Set.of(lazyCreatedAccount),
                lazyCreateTimestamp,
                entity(lazyCreatedAccount, ACCOUNT, lazyCreateTimestamp, false));
        stubBalances(
                lazyCreateTimestamp, List.<Object[]>of(balanceRow(lazyCreatedAccount, 0L, 50L)), lazyCreatedAccount);

        final var snapshot = loader().load(context);

        assertThat(context.getAccounts()).containsExactlyInAnyOrder(ACCOUNT_1, lazyCreatedAccount);
        assertThat(snapshot.createdIds()).containsExactly(lazyCreatedAccount);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, lazyCreatedAccount);
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 90L));
        assertThat(snapshot.balance(lazyCreatedAccount)).isEqualTo(new Balance(0L, 50L));
    }

    @Test
    void loadInDiffModeLoadsCreatedContractsAtEndOfChildRecordWindow() {
        final var context = context(true, ACCOUNT_1);
        // A contract created by a ContractCall only exists once its following child ContractCreate record executes
        context.markCreated(CONTRACT_ID);
        stubChildCreates(LAST_CHILD_TIMESTAMP);
        final var accountIds = Set.of(ACCOUNT_1, CONTRACT_ID);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubEntities(accountIds, CONSENSUS_TIMESTAMP, account(ACCOUNT_1));
        stubBalances(CONSENSUS_TIMESTAMP, List.<Object[]>of(balanceRow(ACCOUNT_1, 100L, 90L)), ACCOUNT_1, CONTRACT_ID);
        stubEntities(
                Set.of(CONTRACT_ID),
                LAST_CHILD_TIMESTAMP,
                entity(CONTRACT_ID, CONTRACT, CONSENSUS_TIMESTAMP + 1L, false));
        stubBalances(LAST_CHILD_TIMESTAMP, List.<Object[]>of(balanceRow(CONTRACT_ID, 0L, 10L)), CONTRACT_ID);

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, CONTRACT_ID);
        assertThat(snapshot.balance(CONTRACT_ID)).isEqualTo(new Balance(0L, 10L));
    }

    @Test
    void loadInDiffModeLoadsPostStatesIncludingDeletions() {
        final var context = context(true, ACCOUNT_1, ACCOUNT_2);
        stubChildCreates(LAST_CHILD_TIMESTAMP);
        final var accountIds = Set.of(ACCOUNT_1, ACCOUNT_2);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1), account(ACCOUNT_2));
        stubEntities(
                accountIds,
                CONSENSUS_TIMESTAMP,
                account(ACCOUNT_1),
                entity(ACCOUNT_2, ACCOUNT, CONSENSUS_TIMESTAMP - 100L, true));
        stubBalances(CONSENSUS_TIMESTAMP, List.<Object[]>of(balanceRow(ACCOUNT_2, 30L, 0L)), ACCOUNT_1, ACCOUNT_2);

        final var snapshot = loader().load(context);

        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.postEntities().get(ACCOUNT_2).getDeleted()).isTrue();
        assertThat(snapshot.createdIds()).isEmpty();
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(0L, 0L));
        assertThat(snapshot.balance(ACCOUNT_2)).isEqualTo(new Balance(30L, 0L));
    }

    @Test
    void loadInDiffModeMarksEntitiesCreatedAtConsensusTimestamp() {
        final var context = context(true, ACCOUNT_1, CONTRACT_ID);
        stubChildCreates(LAST_CHILD_TIMESTAMP);
        final var accountIds = Set.of(ACCOUNT_1, CONTRACT_ID);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubEntities(
                accountIds,
                CONSENSUS_TIMESTAMP,
                entity(ACCOUNT_1, ACCOUNT, null, false),
                entity(CONTRACT_ID, CONTRACT, CONSENSUS_TIMESTAMP, false));
        stubBalances(CONSENSUS_TIMESTAMP, List.of(), ACCOUNT_1, CONTRACT_ID);

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, CONTRACT_ID);
    }

    @Test
    void loadInDiffModeSkipsChildCreatesBeyondTouchedAccountLimit() {
        prestateProperties.setMaxTouchedAccounts(1);
        final var context = context(true, ACCOUNT_1);
        final long lazyCreateTimestamp = CONSENSUS_TIMESTAMP + 2L;
        stubChildCreates(LAST_CHILD_TIMESTAMP, new ChildCryptoCreate(EntityId.of(3002L), lazyCreateTimestamp));
        stubEntities(Set.of(ACCOUNT_1), CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubEntities(Set.of(ACCOUNT_1), CONSENSUS_TIMESTAMP, account(ACCOUNT_1));
        stubBalances(CONSENSUS_TIMESTAMP, List.<Object[]>of(balanceRow(ACCOUNT_1, 100L, 90L)), ACCOUNT_1);

        final var snapshot = loader().load(context);

        assertThat(context.getAccounts()).containsExactly(ACCOUNT_1);
        assertThat(snapshot.createdIds()).isEmpty();
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1);
        verify(entityRepository, never()).findByIdsAndTimestamp(anyCollection(), eq(lazyCreateTimestamp));
    }

    @Test
    void loadWithoutDiffModeKeepsCreatedIdsOfContext() {
        final var context = context(false, ACCOUNT_1);
        context.markCreated(CONTRACT_ID);
        stubEntities(Set.of(ACCOUNT_1, CONTRACT_ID), CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubBalances(CONSENSUS_TIMESTAMP, List.of(), ACCOUNT_1, CONTRACT_ID);

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        verifyNoInteractions(transactionRepository);
    }

    @Test
    void loadWithoutDiffModeLoadsPreStatesOfAccountsAndContracts() {
        final var context = context(false, ACCOUNT_4, ACCOUNT_2, ACCOUNT_1, ACCOUNT_3);
        stubEntities(
                Set.of(ACCOUNT_1, ACCOUNT_2, ACCOUNT_3, ACCOUNT_4),
                CONSENSUS_TIMESTAMP - 1L,
                account(ACCOUNT_1),
                entity(ACCOUNT_2, CONTRACT, 1L, false),
                entity(ACCOUNT_3, TOKEN, 1L, false),
                entity(ACCOUNT_4, ACCOUNT, 1L, true));
        // The IDs are sorted, so that the same accounts always map to the same cache key
        stubBalances(
                CONSENSUS_TIMESTAMP,
                List.<Object[]>of(balanceRow(ACCOUNT_1, 100L, 90L), balanceRow(ACCOUNT_2, 20L, 20L)),
                ACCOUNT_1,
                ACCOUNT_2,
                ACCOUNT_3,
                ACCOUNT_4);

        final var snapshot = loader().load(context);

        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.postEntities()).isEmpty();
        assertThat(snapshot.createdIds()).isEmpty();
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 90L));
        assertThat(snapshot.balance(ACCOUNT_2)).isEqualTo(new Balance(20L, 20L));
        assertThat(snapshot.balance(ACCOUNT_3)).isEqualTo(new Balance(0L, 0L));
        verify(entityRepository, never()).findByIdsAndTimestamp(anyCollection(), eq(CONSENSUS_TIMESTAMP));
        verifyNoInteractions(transactionRepository);
    }

    private static Entity account(final long id) {
        return entity(id, ACCOUNT, 1L, false);
    }

    private static Object[] balanceRow(final long accountId, final long preBalance, final long postBalance) {
        return new Object[] {accountId, preBalance, postBalance};
    }

    private static Entity entity(
            final long id, final EntityType type, final Long createdTimestamp, final boolean deleted) {
        return Entity.builder()
                .createdTimestamp(createdTimestamp)
                .deleted(deleted)
                .id(id)
                .num(id)
                .realm(0L)
                .shard(0L)
                .type(type)
                .build();
    }

    private PrestateContext context(final boolean diffMode, final long... accountIds) {
        final var context = new PrestateContext(
                prestateProperties,
                CONSENSUS_TIMESTAMP,
                CONTRACT_ID,
                PAYER,
                new PrestateRequest(new TransactionHashParameter(Bytes.repeat((byte) 1, 32)), diffMode, false, false),
                null);
        for (final long accountId : accountIds) {
            context.addAccount(accountId);
        }
        return context;
    }

    private PrestateSnapshotLoader loader() {
        return new PrestateSnapshotLoader(
                accountBalanceRepository, entityRepository, systemEntity, transactionRepository);
    }

    private void stubBalances(final long timestamp, final List<Object[]> rows, final Long... sortedAccountIds) {
        when(accountBalanceRepository.findBalancesAroundTimestamp(
                        AdditionalMatchers.aryEq(sortedAccountIds),
                        eq(timestamp),
                        eq(systemEntity.treasuryAccount().getId())))
                .thenReturn(rows);
    }

    private void stubChildCreates(final long toTimestamp, final ChildCryptoCreate... childCreates) {
        when(transactionRepository.findChildCryptoCreates(
                        CONSENSUS_TIMESTAMP, FIRST_CHILD_TIMESTAMP, toTimestamp, EntityId.of(PAYER)))
                .thenReturn(List.of(childCreates));
    }

    private void stubEntities(final Set<Long> accountIds, final long timestamp, final Entity... entities) {
        when(entityRepository.findByIdsAndTimestamp(accountIds, timestamp)).thenReturn(List.of(entities));
    }
}

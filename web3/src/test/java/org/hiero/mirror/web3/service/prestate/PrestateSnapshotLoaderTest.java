// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.common.domain.entity.EntityType.TOKEN;
import static org.hiero.mirror.common.domain.entity.EntityType.TOPIC;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.repository.AccountBalanceRepository;
import org.hiero.mirror.web3.repository.AccountBalanceRepository.AccountBalanceAmount;
import org.hiero.mirror.web3.repository.AccountBalanceRepository.BalanceChange;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.repository.projections.ChildCryptoCreate;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.dao.QueryTimeoutException;

@ExtendWith(MockitoExtension.class)
final class PrestateSnapshotLoaderTest {

    private static final long ACCOUNT_1 = 1001L;
    private static final long ACCOUNT_2 = 1002L;
    private static final long ACCOUNT_3 = 1003L;
    private static final long ACCOUNT_4 = 1004L;
    private static final long CONSENSUS_TIMESTAMP = 1_000_000L;
    private static final long CONTRACT_ID = 4001L;
    private static final long FIRST_CHILD_TIMESTAMP = CONSENSUS_TIMESTAMP - 3L;
    private static final long HOLLOW_ACCOUNT = 3003L;
    private static final long LAST_CHILD_TIMESTAMP = CONSENSUS_TIMESTAMP + 50L;
    private static final long PAYER = 2002L;

    @Mock
    private AccountBalanceRepository accountBalanceRepository;

    @Mock
    private EntityRepository entityRepository;

    private final CacheManager prestateCacheManager = new ConcurrentMapCacheManager();

    private final PrestateProperties prestateProperties = new PrestateProperties();

    private final SystemEntity systemEntity = new SystemEntity(CommonProperties.getInstance());

    @Mock
    private TransactionRepository transactionRepository;

    private final Web3Properties web3Properties = new Web3Properties();

    @Test
    void loadFailureIsNotCached() {
        final var failure = new QueryTimeoutException("canceling statement due to statement timeout");
        when(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong()))
                .thenThrow(failure)
                .thenReturn(List.of(new AccountBalanceAmount(ACCOUNT_1, 100L)));
        final var loader = loader();

        assertThatThrownBy(() -> loadInContext(loader)).isSameAs(failure);
        assertThat(loadInContext(loader).balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 100L));
    }

    @Test
    void loadSharesFailureWithWaitingRequests() {
        final var failure = new QueryTimeoutException("canceling statement due to statement timeout");
        final var release = new CountDownLatch(1);
        when(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong()))
                .thenAnswer(_ -> {
                    release.await();
                    throw failure;
                });
        setTimeout(Duration.ofMinutes(1L));

        final var requests = startConcurrentRequests(loader(), 20);
        release.countDown();

        for (final var request : requests) {
            assertThatThrownBy(request::get).hasCause(failure);
        }
        verify(accountBalanceRepository, times(1))
                .findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong());
    }

    @Test
    void loadSharesResultWithWaitingRequests() throws Exception {
        final var release = new CountDownLatch(1);
        when(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong()))
                .thenAnswer(_ -> {
                    release.await();
                    return List.of(new AccountBalanceAmount(ACCOUNT_1, 100L));
                });
        setTimeout(Duration.ofMinutes(1L));

        final var requests = startConcurrentRequests(loader(), 20);
        release.countDown();

        for (final var request : requests) {
            assertThat(request.get().balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 100L));
        }
        verify(accountBalanceRepository, times(1))
                .findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong());
    }

    @Test
    void loadStopsWaitingForAnotherRequestAtItsOwnTimeout() throws Exception {
        final var release = new CountDownLatch(1);
        when(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong()))
                .thenAnswer(_ -> {
                    release.await();
                    return List.of(new AccountBalanceAmount(ACCOUNT_1, 100L));
                });
        setTimeout(Duration.ofMillis(200L));
        final var loader = loader();
        final var loading = startConcurrentRequests(loader, 1).getFirst();

        try {
            // The other request is still loading, so this one can only end by its own timeout
            assertThatThrownBy(() -> loadInContext(loader)).isInstanceOf(QueryTimeoutException.class);
            assertThat(loading.isDone()).isFalse();
        } finally {
            release.countDown();
        }

        assertThat(loading.get().balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 100L));
        verify(accountBalanceRepository, times(1))
                .findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong());
    }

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
        // The balance changes include the transfers of the following child records, so the lazy create debits the
        // existing account as well as it credits the created one
        stubBalances(List.of(new AccountBalanceAmount(ACCOUNT_1, 100L)), ACCOUNT_1, lazyCreatedAccount);
        stubBalanceChanges(new BalanceChange(ACCOUNT_1, -50L), new BalanceChange(lazyCreatedAccount, 50L));
        stubEntities(
                Set.of(lazyCreatedAccount),
                lazyCreateTimestamp,
                entity(lazyCreatedAccount, ACCOUNT, lazyCreateTimestamp, false));

        final var snapshot = loader().load(context);

        assertThat(context.getAccounts()).containsExactlyInAnyOrder(ACCOUNT_1, lazyCreatedAccount);
        assertThat(snapshot.createdIds()).containsExactly(lazyCreatedAccount);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, lazyCreatedAccount);
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 50L));
        assertThat(snapshot.balance(lazyCreatedAccount)).isEqualTo(new Balance(0L, 50L));
        verify(accountBalanceRepository, times(1))
                .findHistoricalAccountBalancesUpToTimestamp(any(), anyLong(), anyLong());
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
        stubBalances(List.of(new AccountBalanceAmount(ACCOUNT_1, 100L)), ACCOUNT_1, CONTRACT_ID);
        stubBalanceChanges(new BalanceChange(ACCOUNT_1, -20L), new BalanceChange(CONTRACT_ID, 10L));
        stubEntities(
                Set.of(CONTRACT_ID),
                LAST_CHILD_TIMESTAMP,
                entity(CONTRACT_ID, CONTRACT, CONSENSUS_TIMESTAMP + 1L, false));

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, CONTRACT_ID);
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 80L));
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
        stubBalances(List.of(new AccountBalanceAmount(ACCOUNT_2, 30L)), ACCOUNT_1, ACCOUNT_2);
        stubBalanceChanges(new BalanceChange(ACCOUNT_2, -30L));

        final var snapshot = loader().load(context);

        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.postEntities().get(ACCOUNT_2).deleted()).isTrue();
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
        stubBalances(List.of(), ACCOUNT_1, CONTRACT_ID);

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, CONTRACT_ID);
    }

    @Test
    void loadInDiffModeMarksAccountsCreatedByPrecedingChildRecords() {
        final var context = context(true, ACCOUNT_1);
        // A hollow account auto-created right before the transaction already exists at the pre state timestamp
        stubChildCreates(
                LAST_CHILD_TIMESTAMP, new ChildCryptoCreate(EntityId.of(HOLLOW_ACCOUNT), CONSENSUS_TIMESTAMP - 1L));
        final var accountIds = Set.of(ACCOUNT_1, HOLLOW_ACCOUNT);
        final var hollowAccount = entity(HOLLOW_ACCOUNT, ACCOUNT, CONSENSUS_TIMESTAMP - 1L, false);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1), hollowAccount);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP, account(ACCOUNT_1), hollowAccount);
        stubBalances(
                List.of(new AccountBalanceAmount(ACCOUNT_1, 100L), new AccountBalanceAmount(HOLLOW_ACCOUNT, 10L)),
                ACCOUNT_1,
                HOLLOW_ACCOUNT);

        final var snapshot = loader().load(context);

        assertThat(context.getAccounts()).containsExactlyInAnyOrder(ACCOUNT_1, HOLLOW_ACCOUNT);
        assertThat(snapshot.createdIds()).containsExactly(HOLLOW_ACCOUNT);
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1, HOLLOW_ACCOUNT);
        // Its state exists at the transaction's consensus timestamp, so it is not looked up at a later one
        verify(entityRepository, times(2)).findStatesByIdsAndTimestamp(any(), anyLong());
    }

    @Test
    void loadInDiffModeSkipsChildCreatesBeyondTouchedAccountLimit() {
        prestateProperties.setMaxTouchedAccounts(1);
        final var context = context(true, ACCOUNT_1);
        final long lazyCreateTimestamp = CONSENSUS_TIMESTAMP + 2L;
        stubChildCreates(LAST_CHILD_TIMESTAMP, new ChildCryptoCreate(EntityId.of(3002L), lazyCreateTimestamp));
        stubEntities(Set.of(ACCOUNT_1), CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubEntities(Set.of(ACCOUNT_1), CONSENSUS_TIMESTAMP, account(ACCOUNT_1));
        stubBalances(List.of(new AccountBalanceAmount(ACCOUNT_1, 100L)), ACCOUNT_1);

        final var snapshot = loader().load(context);

        assertThat(context.getAccounts()).containsExactly(ACCOUNT_1);
        assertThat(snapshot.createdIds()).isEmpty();
        assertThat(snapshot.postEntities()).containsOnlyKeys(ACCOUNT_1);
        verify(entityRepository, never()).findStatesByIdsAndTimestamp(any(), eq(lazyCreateTimestamp));
    }

    @Test
    void loadServesRepeatedRequestsFromCache() {
        stubChildCreates(LAST_CHILD_TIMESTAMP);
        final var accountIds = Set.of(ACCOUNT_1, ACCOUNT_2);
        stubEntities(accountIds, CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1), account(ACCOUNT_2));
        stubEntities(accountIds, CONSENSUS_TIMESTAMP, account(ACCOUNT_1), account(ACCOUNT_2));
        stubBalances(List.of(new AccountBalanceAmount(ACCOUNT_1, 100L)), ACCOUNT_1, ACCOUNT_2);
        stubBalanceChanges(new BalanceChange(ACCOUNT_1, -10L));
        final var loader = loader();

        final var first = loader.load(context(true, ACCOUNT_1, ACCOUNT_2));
        final var second = loader.load(context(true, ACCOUNT_2, ACCOUNT_1));

        assertThat(second).isEqualTo(first);
        assertThat(second.preEntities()).isSameAs(first.preEntities());
        assertThat(second.postEntities()).isSameAs(first.postEntities());
        assertThat(second.balanceChanges()).isSameAs(first.balanceChanges());
        assertThat(second.preBalances()).isSameAs(first.preBalances());
        verify(entityRepository, times(1))
                .findStatesByIdsAndTimestamp(sorted(accountIds), eq(CONSENSUS_TIMESTAMP - 1L));
        verify(entityRepository, times(1)).findStatesByIdsAndTimestamp(sorted(accountIds), eq(CONSENSUS_TIMESTAMP));
        verify(accountBalanceRepository, times(1)).findBalanceChanges(CONSENSUS_TIMESTAMP, LAST_CHILD_TIMESTAMP, PAYER);
        verify(accountBalanceRepository, times(1))
                .findHistoricalAccountBalancesUpToTimestamp(
                        List.of(ACCOUNT_1, ACCOUNT_2),
                        CONSENSUS_TIMESTAMP - 1L,
                        systemEntity.treasuryAccount().getId());
    }

    @Test
    void loadWithoutDiffModeKeepsCreatedIdsOfContext() {
        final var context = context(false, ACCOUNT_1);
        context.markCreated(CONTRACT_ID);
        stubEntities(Set.of(ACCOUNT_1, CONTRACT_ID), CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubBalances(List.of(), ACCOUNT_1, CONTRACT_ID);

        final var snapshot = loader().load(context);

        assertThat(snapshot.createdIds()).containsExactly(CONTRACT_ID);
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        // As in Geth, a contract the transaction creates is left out of the pre state, so it is not looked up
        verify(entityRepository, never()).findStatesByIdsAndTimestamp(any(), eq(LAST_CHILD_TIMESTAMP));
    }

    @Test
    void loadWithoutDiffModeMarksTouchedAccountsCreatedByPrecedingChildRecords() {
        final var context = context(false, ACCOUNT_1, HOLLOW_ACCOUNT);
        final long untouchedHollowAccount = 3004L;
        stubChildCreates(
                LAST_CHILD_TIMESTAMP,
                new ChildCryptoCreate(EntityId.of(HOLLOW_ACCOUNT), CONSENSUS_TIMESTAMP - 2L),
                new ChildCryptoCreate(EntityId.of(untouchedHollowAccount), CONSENSUS_TIMESTAMP - 1L));
        stubEntities(
                Set.of(ACCOUNT_1, HOLLOW_ACCOUNT),
                CONSENSUS_TIMESTAMP - 1L,
                account(ACCOUNT_1),
                entity(HOLLOW_ACCOUNT, ACCOUNT, CONSENSUS_TIMESTAMP - 2L, false));
        stubBalances(List.of(), ACCOUNT_1, HOLLOW_ACCOUNT);

        final var snapshot = loader().load(context);

        // The hollow account exists at the pre state timestamp, but it is created by the transaction, so it has no pre
        // state to report. A created account that is not touched otherwise is not added, as it has no pre state either.
        assertThat(snapshot.createdIds()).containsExactly(HOLLOW_ACCOUNT);
        assertThat(context.getAccounts()).containsExactlyInAnyOrder(ACCOUNT_1, HOLLOW_ACCOUNT);
        assertThat(snapshot.postEntities()).isEmpty();
    }

    @Test
    void loadWithoutDiffModeLeavesOutAccountsThatDoNotExistYet() {
        // As in Geth and Reth, an account that only comes into existence with the transaction, such as the recipient
        // of a lazy create, has no pre state, so it is not looked up at any later timestamp
        final long lazyCreatedAccount = 3002L;
        final var context = context(false, ACCOUNT_1, lazyCreatedAccount);
        stubEntities(Set.of(ACCOUNT_1, lazyCreatedAccount), CONSENSUS_TIMESTAMP - 1L, account(ACCOUNT_1));
        stubBalances(List.of(), ACCOUNT_1, lazyCreatedAccount);

        final var snapshot = loader().load(context);

        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1);
        assertThat(snapshot.postEntities()).isEmpty();
        verify(entityRepository, times(1)).findStatesByIdsAndTimestamp(any(), anyLong());
    }

    @Test
    void loadWithoutDiffModeLoadsPreStatesOfAccountsAndContracts() {
        final long topic = 1005L;
        final var context = context(false, ACCOUNT_4, ACCOUNT_2, ACCOUNT_1, ACCOUNT_3, topic);
        stubEntities(
                Set.of(ACCOUNT_1, ACCOUNT_2, ACCOUNT_3, ACCOUNT_4, topic),
                CONSENSUS_TIMESTAMP - 1L,
                entity(ACCOUNT_1, ACCOUNT, 1L, false, 1L, 7L),
                entity(ACCOUNT_2, CONTRACT, 1L, false),
                entity(ACCOUNT_3, TOKEN, 1L, false),
                entity(ACCOUNT_4, ACCOUNT, 1L, true),
                entity(topic, TOPIC, 1L, false));
        // The IDs are sorted, so that the same accounts always result in the same query
        stubBalances(
                List.of(new AccountBalanceAmount(ACCOUNT_1, 100L), new AccountBalanceAmount(ACCOUNT_2, 20L)),
                ACCOUNT_1,
                ACCOUNT_2,
                ACCOUNT_3,
                ACCOUNT_4,
                topic);

        final var snapshot = loader().load(context);

        // Tokens are left out like any other entity that is neither an account nor a contract
        assertThat(snapshot.preEntities()).containsOnlyKeys(ACCOUNT_1, ACCOUNT_2);
        assertThat(snapshot.preEntities().get(ACCOUNT_1).ethereumNonce()).isEqualTo(7L);
        assertThat(snapshot.preEntities().get(ACCOUNT_2).ethereumNonce()).isZero();
        assertThat(snapshot.postEntities()).isEmpty();
        assertThat(snapshot.createdIds()).isEmpty();
        assertThat(snapshot.balance(ACCOUNT_1)).isEqualTo(new Balance(100L, 100L));
        assertThat(snapshot.balance(ACCOUNT_2)).isEqualTo(new Balance(20L, 20L));
        assertThat(snapshot.balance(ACCOUNT_3)).isEqualTo(new Balance(0L, 0L));
        verify(accountBalanceRepository, never()).findBalanceChanges(anyLong(), anyLong(), anyLong());
        verify(entityRepository, never()).findStatesByIdsAndTimestamp(any(), eq(CONSENSUS_TIMESTAMP));
    }

    private static PrestateEntity account(final long id) {
        return entity(id, ACCOUNT, 1L, false);
    }

    /**
     * A row of {@link EntityRepository#findStatesByIdsAndTimestamp}.
     */
    private static PrestateEntity entity(
            final long id, final EntityType type, final Long createdTimestamp, final boolean deleted) {
        return entity(id, type, createdTimestamp, deleted, 1L, null);
    }

    private static PrestateEntity entity(
            final long id,
            final EntityType type,
            final Long createdTimestamp,
            final boolean deleted,
            final long timestampLower,
            final Long ethereumNonce) {
        return new PrestateEntity(
                id,
                type,
                deleted,
                null,
                null,
                createdTimestamp != null ? createdTimestamp : 0L,
                timestampLower,
                ethereumNonce != null ? ethereumNonce : 0L);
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
                accountBalanceRepository,
                entityRepository,
                prestateCacheManager,
                systemEntity,
                transactionRepository,
                web3Properties);
    }

    private PrestateSnapshot loadInContext(final PrestateSnapshotLoader loader) {
        return ContractCallContext.run(_ -> loader.load(context(false, ACCOUNT_1)));
    }

    private void setTimeout(final Duration timeout) {
        final var apiProperties = new ApiProperties();
        apiProperties.getResponse().setTimeout(timeout);
        web3Properties.setApi(Map.of(PRESTATE, apiProperties));
    }

    /**
     * Starts requests for the same transaction and returns once one of them runs the query of the balances and all the
     * others wait for it.
     */
    private List<FutureTask<PrestateSnapshot>> startConcurrentRequests(
            final PrestateSnapshotLoader loader, final int count) {
        final var requests = new ArrayList<FutureTask<PrestateSnapshot>>(count);
        final var threads = new ArrayList<Thread>(count);
        for (int i = 0; i < count; i++) {
            final var request = new FutureTask<>(() -> loadInContext(loader));
            requests.add(request);
            threads.add(Thread.ofVirtual().start(request));
        }

        // The query waits without a timeout and the other requests with one
        await().atMost(Duration.ofSeconds(10L))
                .untilAsserted(() -> assertThat(threads)
                        .extracting(Thread::getState)
                        .isSubsetOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
                        .containsOnlyOnce(Thread.State.WAITING));
        return requests;
    }

    /**
     * Matches the sorted array of the IDs that the loader passes to the repository.
     */
    private static Long[] sorted(final Set<Long> accountIds) {
        final var sortedIds = accountIds.toArray(Long[]::new);
        Arrays.sort(sortedIds);
        return AdditionalMatchers.aryEq(sortedIds);
    }

    private void stubBalanceChanges(final BalanceChange... changes) {
        when(accountBalanceRepository.findBalanceChanges(CONSENSUS_TIMESTAMP, LAST_CHILD_TIMESTAMP, PAYER))
                .thenReturn(List.of(changes));
    }

    private void stubBalances(final List<AccountBalanceAmount> rows, final Long... sortedAccountIds) {
        when(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(
                        List.of(sortedAccountIds),
                        CONSENSUS_TIMESTAMP - 1L,
                        systemEntity.treasuryAccount().getId()))
                .thenReturn(rows);
    }

    private void stubChildCreates(final long toTimestamp, final ChildCryptoCreate... childCreates) {
        when(transactionRepository.findChildCryptoCreates(
                        CONSENSUS_TIMESTAMP, FIRST_CHILD_TIMESTAMP, toTimestamp, EntityId.of(PAYER)))
                .thenReturn(List.of(childCreates));
    }

    private void stubEntities(final Set<Long> accountIds, final long timestamp, final PrestateEntity... entities) {
        when(entityRepository.findStatesByIdsAndTimestamp(sorted(accountIds), eq(timestamp)))
                .thenReturn(List.of(entities));
    }
}

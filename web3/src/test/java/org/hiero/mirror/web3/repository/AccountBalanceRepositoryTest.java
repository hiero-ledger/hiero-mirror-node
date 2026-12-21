// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.repository.AccountBalanceRepository.BalanceAroundTimestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@RequiredArgsConstructor
class AccountBalanceRepositoryTest extends Web3IntegrationTest {

    static final long TRANSFER_AMOUNT = 10L;
    static final long TRANSFER_INCREMENT = 1L;
    private static final long MAX_FOLLOWING_CHILD_RECORDS = 50L;
    private static final long PAYER_ACCOUNT_ID = 2002L;
    private final AccountBalanceRepository accountBalanceRepository;

    @Test
    void findHistoricalByIdAndTimestampLessThanBlockTimestamp() {
        var accountBalance = domainBuilder.accountBalance().persist();
        assertThat(accountBalanceRepository.findByIdAndTimestampLessThan(
                        accountBalance.getId().getAccountId().getId(),
                        accountBalance.getId().getConsensusTimestamp() + 1L))
                .get()
                .isEqualTo(accountBalance);
    }

    @Test
    void findHistoricalByIdAndTimestampEqualToBlockTimestamp() {
        var accountBalance = domainBuilder.accountBalance().persist();
        assertThat(accountBalanceRepository.findByIdAndTimestampLessThan(
                        accountBalance.getId().getAccountId().getId(),
                        accountBalance.getId().getConsensusTimestamp()))
                .get()
                .isEqualTo(accountBalance);
    }

    @Test
    void findHistoricalByIdAndTimestampGreaterThanBlockTimestamp() {
        var accountBalance = domainBuilder.accountBalance().persist();
        assertThat(accountBalanceRepository.findByIdAndTimestampLessThan(
                        accountBalance.getId().getAccountId().getId(),
                        accountBalance.getId().getConsensusTimestamp() - 1L))
                .isEmpty();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            0, 0
            1, 5
            """)
    void shouldNotIncludeBalanceBeforeConsensusTimestamp(long shard, long realm) {
        commonProperties.setShard(shard);
        commonProperties.setRealm(realm);
        var treasuryAccount = systemEntity.treasuryAccount();
        var accountBalance1 = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        long consensusTimestamp = accountBalance1.getId().getConsensusTimestamp();

        persistCryptoTransfersBefore(3, consensusTimestamp, accountBalance1);

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountBalance1.getId().getAccountId().getId(),
                        consensusTimestamp + 10L,
                        treasuryAccount.getId()))
                .get()
                .isEqualTo(accountBalance1.getBalance());
    }

    @Test
    void shouldIncludeBalanceDuringValidTimestampRange() {
        var treasuryAccount = systemEntity.treasuryAccount();
        var accountBalance1 = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();

        long consensusTimestamp = accountBalance1.getId().getConsensusTimestamp();
        long historicalAccountBalance = accountBalance1.getBalance();

        persistCryptoTransfers(3, consensusTimestamp, accountBalance1);
        historicalAccountBalance += TRANSFER_AMOUNT * 3;

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountBalance1.getId().getAccountId().getId(),
                        consensusTimestamp + 10L,
                        treasuryAccount.getId()))
                .get()
                .isEqualTo(historicalAccountBalance);
    }

    @Test
    void shouldNotIncludeBalanceAfterTimestampFilter() {
        var treasuryAccount = systemEntity.treasuryAccount();
        var accountBalance1 = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount))
                        .balance(1L))
                .persist();
        long consensusTimestamp = accountBalance1.getId().getConsensusTimestamp();
        long historicalAccountBalance = accountBalance1.getBalance();

        persistCryptoTransfers(3, consensusTimestamp, accountBalance1);
        historicalAccountBalance += TRANSFER_AMOUNT * 3;

        persistCryptoTransfers(3, consensusTimestamp + 10, accountBalance1);

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountBalance1.getId().getAccountId().getId(),
                        consensusTimestamp + 10L,
                        treasuryAccount.getId()))
                .get()
                .isEqualTo(historicalAccountBalance);
    }

    @Test
    void shouldGetBalanceWhenAccountBalanceEntryIsMissingTimestampBeforeTheAccountCreation() {
        // Test case: account_balance entry BEFORE crypto transfers is missing
        // pass timestamp that is before the initial balance transfer and account creation
        long accountId = 123L;
        long initialBalance = 15L;
        Entity account = domainBuilder
                .entity()
                .customize(a -> a.id(accountId).balance(initialBalance))
                .persist();
        long accountCreationTimestamp = account.getCreatedTimestamp();

        var initialTransfer = domainBuilder
                .cryptoTransfer()
                .customize(
                        b -> b.amount(initialBalance).entityId(accountId).consensusTimestamp(accountCreationTimestamp))
                .persist();

        // second transfer
        domainBuilder
                .cryptoTransfer()
                .customize(b -> b.amount(TRANSFER_AMOUNT)
                        .entityId(accountId)
                        .consensusTimestamp(initialTransfer.getConsensusTimestamp() + 2L))
                .persist();
        long treasuryAccountId = systemEntity.treasuryAccount().getId();
        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountId, accountCreationTimestamp - 1, treasuryAccountId))
                .get()
                .isEqualTo(0L);
    }

    @Test
    void shouldGetBalanceWhenAccountBalanceEntryIsMissingMatchingTheInitialBalance() {
        // Test case: account_balance entry BEFORE crypto transfers is missing
        // usually the account_balance gets persisted ~8 mins after the account creation
        // pass timestamp that is equal to the initial balance transfer
        long accountId = 123L;
        long initialBalance = 15L;
        Entity account = domainBuilder
                .entity()
                .customize(a -> a.id(accountId).balance(initialBalance))
                .persist();
        long accountCreationTimestamp = account.getCreatedTimestamp();

        // account creation initial transfer
        var initialTransfer = domainBuilder
                .cryptoTransfer()
                .customize(
                        b -> b.amount(initialBalance).entityId(accountId).consensusTimestamp(accountCreationTimestamp))
                .persist();
        var secondTransfer = domainBuilder
                .cryptoTransfer()
                .customize(b -> b.amount(TRANSFER_AMOUNT)
                        .entityId(accountId)
                        .consensusTimestamp(initialTransfer.getConsensusTimestamp() + 2L))
                .persist();
        long timestampBetweenTheTransfers = initialTransfer.getConsensusTimestamp() + 1L;
        long treasuryAccountId = systemEntity.treasuryAccount().getId();

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountId, timestampBetweenTheTransfers, treasuryAccountId))
                .get()
                .isEqualTo(initialBalance);

        domainBuilder
                .cryptoTransfer()
                .customize(b -> b.amount(TRANSFER_AMOUNT)
                        .entityId(accountId)
                        .consensusTimestamp(secondTransfer.getConsensusTimestamp() + 2L))
                .persist();
        long timestampBetweenSecondAndThirdTheTransfers = secondTransfer.getConsensusTimestamp() + 1L;

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountId, timestampBetweenSecondAndThirdTheTransfers, treasuryAccountId))
                .get()
                .isEqualTo(TRANSFER_AMOUNT + initialBalance);
    }

    @Test
    void findBalancesAroundTimestampMatchesSingleAccountQuery() {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        final long snapshotTimestamp = treasuryBalance.getId().getConsensusTimestamp();

        final var first = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, domainBuilder.entityId()))
                        .balance(100L))
                .persist();
        final var second = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, domainBuilder.entityId()))
                        .balance(250L))
                .persist();
        final long consensusTimestamp = snapshotTimestamp + 10L;
        persistCryptoTransfer(snapshotTimestamp + 1, first);
        persistCryptoTransfer(snapshotTimestamp + 1, second);
        // Transfers of the transaction itself only count towards the post balance
        persistCryptoTransfer(consensusTimestamp, first);
        // Transfers after the transaction are ignored
        persistCryptoTransfer(consensusTimestamp + 1, second);

        final long firstId = first.getId().getAccountId().getId();
        final long secondId = second.getId().getAccountId().getId();
        final long treasuryAccountId = treasuryAccount.getId();

        final long firstPre = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(firstId, consensusTimestamp - 1, treasuryAccountId)
                .orElseThrow();
        final long firstPost = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(firstId, consensusTimestamp, treasuryAccountId)
                .orElseThrow();
        final long secondPre = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(secondId, consensusTimestamp - 1, treasuryAccountId)
                .orElseThrow();

        assertThat(firstPost).isEqualTo(firstPre + TRANSFER_AMOUNT);
        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[] {firstId, secondId, 999_999L},
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccountId))
                .extracting(
                        BalanceAroundTimestamp::accountId,
                        BalanceAroundTimestamp::preBalance,
                        BalanceAroundTimestamp::postBalance)
                .containsExactlyInAnyOrder(tuple(firstId, firstPre, firstPost), tuple(secondId, secondPre, secondPre));
    }

    @Test
    void findBalancesAroundTimestampAppliesTransfersOfFollowingChildRecords() {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        final long snapshotTimestamp = treasuryBalance.getId().getConsensusTimestamp();
        final var contractBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, domainBuilder.entityId()))
                        .balance(100L))
                .persist();
        final long contractId = contractBalance.getId().getAccountId().getId();
        final long createdId = domainBuilder.entityId().getId();
        final long consensusTimestamp = snapshotTimestamp + 10L;
        final long childTimestamp = consensusTimestamp + 2L;
        final long otherTimestamp = consensusTimestamp + 3L;
        persistTransfer(consensusTimestamp, contractId, -10L);
        // A following child record of the transaction, such as a lazy create, moves 30 from the existing contract to
        // the account it creates
        persistTransaction(childTimestamp, consensusTimestamp);
        persistTransfer(childTimestamp, contractId, -30L);
        persistTransfer(childTimestamp, createdId, 30L);
        // Another transaction of the same payer within the window of following child records is left out
        persistTransaction(otherTimestamp, null);
        persistTransfer(otherTimestamp, contractId, -5L);
        persistTransfer(otherTimestamp, createdId, 5L);

        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[] {contractId, createdId},
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccount.getId()))
                .extracting(
                        BalanceAroundTimestamp::accountId,
                        BalanceAroundTimestamp::preBalance,
                        BalanceAroundTimestamp::postBalance)
                .containsExactlyInAnyOrder(tuple(contractId, 100L, 60L), tuple(createdId, 0L, 30L));
    }

    @Test
    void findBalancesAroundTimestampOfNoAccounts() {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        final long consensusTimestamp = treasuryBalance.getId().getConsensusTimestamp() + 10L;

        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[0],
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccount.getId()))
                .isEmpty();
    }

    @Test
    void findBalancesAroundTimestampSumsOnlyTransfersAfterAccountSnapshot() {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final long treasuryAccountId = treasuryAccount.getId();
        // The account only has a snapshot at the older of the two treasury snapshots
        final var accountBalance =
                domainBuilder.accountBalance().customize(ab -> ab.balance(100L)).persist();
        final long accountSnapshotTimestamp = accountBalance.getId().getConsensusTimestamp();
        final long accountId = accountBalance.getId().getAccountId().getId();
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(accountSnapshotTimestamp, treasuryAccount)))
                .persist();
        // Already reflected in the snapshot of the account
        persistCryptoTransfer(accountSnapshotTimestamp - 1, accountBalance);
        persistCryptoTransfer(accountSnapshotTimestamp, accountBalance);
        persistCryptoTransfer(accountSnapshotTimestamp + 1, accountBalance);
        final long snapshotTimestamp = accountSnapshotTimestamp + 5L;
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, treasuryAccount)))
                .persist();
        persistCryptoTransfer(snapshotTimestamp + 1, accountBalance);
        final long consensusTimestamp = snapshotTimestamp + 10L;
        persistCryptoTransfer(consensusTimestamp, accountBalance);
        // An account without any snapshot gets all its transfers
        final var transferOnly = domainBuilder
                .cryptoTransfer()
                .customize(ct -> ct.amount(TRANSFER_AMOUNT).consensusTimestamp(accountSnapshotTimestamp - 1))
                .persist();
        final long transferOnlyId = transferOnly.getId().getEntityId();

        final long pre = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(accountId, consensusTimestamp - 1, treasuryAccountId)
                .orElseThrow();

        assertThat(pre).isEqualTo(100L + 2 * TRANSFER_AMOUNT);
        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[] {accountId, transferOnlyId},
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccountId))
                .extracting(
                        BalanceAroundTimestamp::accountId,
                        BalanceAroundTimestamp::preBalance,
                        BalanceAroundTimestamp::postBalance)
                .containsExactlyInAnyOrder(
                        tuple(accountId, pre, pre + TRANSFER_AMOUNT),
                        tuple(transferOnlyId, TRANSFER_AMOUNT, TRANSFER_AMOUNT));
    }

    @ParameterizedTest
    @CsvSource({"98", "800"})
    void findBalancesAroundTimestampOfAccountExcludedFromTransferIndex(final long accountId) {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final long treasuryAccountId = treasuryAccount.getId();
        final var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        final long snapshotTimestamp = treasuryBalance.getId().getConsensusTimestamp();
        final var accountBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, EntityId.of(accountId)))
                        .balance(100L))
                .persist();
        final var other = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, domainBuilder.entityId()))
                        .balance(250L))
                .persist();
        final long otherId = other.getId().getAccountId().getId();
        final long consensusTimestamp = snapshotTimestamp + 10L;
        persistCryptoTransfer(snapshotTimestamp, accountBalance);
        persistCryptoTransfer(snapshotTimestamp + 1, accountBalance);
        persistCryptoTransfer(snapshotTimestamp + 1, other);
        persistCryptoTransfer(consensusTimestamp, accountBalance);
        persistCryptoTransfer(consensusTimestamp + 1, accountBalance);

        final long pre = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(accountId, consensusTimestamp - 1, treasuryAccountId)
                .orElseThrow();

        assertThat(pre).isEqualTo(100L + TRANSFER_AMOUNT);
        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[] {accountId, otherId},
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccountId))
                .extracting(
                        BalanceAroundTimestamp::accountId,
                        BalanceAroundTimestamp::preBalance,
                        BalanceAroundTimestamp::postBalance)
                .containsExactlyInAnyOrder(
                        tuple(accountId, pre, pre + TRANSFER_AMOUNT),
                        tuple(otherId, 250L + TRANSFER_AMOUNT, 250L + TRANSFER_AMOUNT));
    }

    @Test
    void findBalancesAroundTimestampUsesSnapshotAtStartOfWindow() {
        final var treasuryAccount = systemEntity.treasuryAccount();
        final var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        final long snapshotTimestamp = treasuryBalance.getId().getConsensusTimestamp();
        final var accountBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(snapshotTimestamp, domainBuilder.entityId()))
                        .balance(100L))
                .persist();
        final long accountId = accountBalance.getId().getAccountId().getId();
        final long treasuryAccountId = treasuryAccount.getId();
        // The only snapshot is exactly 31 days before the transaction
        final long consensusTimestamp = snapshotTimestamp + 2_678_400_000_000_000L;

        assertThat(accountBalanceRepository.findHistoricalAccountBalanceUpToTimestamp(
                        accountId, consensusTimestamp - 1, treasuryAccountId))
                .contains(100L);
        assertThat(accountBalanceRepository.findBalancesAroundTimestamp(
                        new Long[] {accountId},
                        consensusTimestamp,
                        consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS,
                        PAYER_ACCOUNT_ID,
                        treasuryAccountId))
                .extracting(
                        BalanceAroundTimestamp::accountId,
                        BalanceAroundTimestamp::preBalance,
                        BalanceAroundTimestamp::postBalance)
                .containsExactly(tuple(accountId, 100L, 100L));
    }

    private void persistCryptoTransfersBefore(int count, long baseTimestamp, AccountBalance accountBalance1) {
        for (int i = 0; i < count; i++) {
            long timestamp = baseTimestamp - TRANSFER_INCREMENT * (i + 1L);
            persistCryptoTransfer(timestamp, accountBalance1);
        }
    }

    private void persistCryptoTransfers(int count, long baseTimestamp, AccountBalance accountBalance1) {
        for (int i = 0; i < count; i++) {
            long timestamp = baseTimestamp + TRANSFER_INCREMENT * (i + 1L);
            persistCryptoTransfer(timestamp, accountBalance1);
        }
    }

    private void persistTransaction(final long consensusTimestamp, final Long parentConsensusTimestamp) {
        domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(consensusTimestamp)
                        .parentConsensusTimestamp(parentConsensusTimestamp)
                        .payerAccountId(EntityId.of(PAYER_ACCOUNT_ID)))
                .persist();
    }

    private void persistTransfer(final long consensusTimestamp, final long accountId, final long amount) {
        domainBuilder
                .cryptoTransfer()
                .customize(ct -> ct.amount(amount)
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(accountId)
                        .payerAccountId(EntityId.of(PAYER_ACCOUNT_ID)))
                .persist();
    }

    private void persistCryptoTransfer(long timestamp, AccountBalance accountBalance1) {
        domainBuilder
                .cryptoTransfer()
                .customize(b -> b.amount(TRANSFER_AMOUNT)
                        .entityId(accountBalance1.getId().getAccountId().getId())
                        .consensusTimestamp(timestamp))
                .persist();
    }
}

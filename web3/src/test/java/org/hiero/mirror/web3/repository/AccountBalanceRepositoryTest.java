// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.ErrataType;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.repository.AccountBalanceRepository.AccountBalanceAmount;
import org.hiero.mirror.web3.repository.AccountBalanceRepository.BalanceChange;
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
    void findHistoricalAccountBalancesUpToTimestampMatchesSingleAccountQuery() {
        var treasuryAccount = systemEntity.treasuryAccount();
        var treasuryBalance = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(domainBuilder.timestamp(), treasuryAccount)))
                .persist();
        long consensusTimestamp = treasuryBalance.getId().getConsensusTimestamp();

        var first = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(consensusTimestamp, domainBuilder.entityId()))
                        .balance(100L))
                .persist();
        var second = domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(consensusTimestamp, domainBuilder.entityId()))
                        .balance(250L))
                .persist();
        persistCryptoTransfer(consensusTimestamp + 1, first);
        persistCryptoTransfer(consensusTimestamp + 1, second);

        long firstId = first.getId().getAccountId().getId();
        long secondId = second.getId().getAccountId().getId();
        long queryTimestamp = consensusTimestamp + 10L;
        long treasuryAccountId = treasuryAccount.getId();

        long expectedFirst = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(firstId, queryTimestamp, treasuryAccountId)
                .orElseThrow();
        long expectedSecond = accountBalanceRepository
                .findHistoricalAccountBalanceUpToTimestamp(secondId, queryTimestamp, treasuryAccountId)
                .orElseThrow();

        assertThat(accountBalanceRepository.findHistoricalAccountBalancesUpToTimestamp(
                        List.of(firstId, secondId, 999_999L), queryTimestamp, treasuryAccountId))
                .extracting(AccountBalanceAmount::accountId, AccountBalanceAmount::balance)
                .containsExactlyInAnyOrder(tuple(firstId, expectedFirst), tuple(secondId, expectedSecond));
    }

    @Test
    void findBalanceChangesIncludesFollowingChildRecords() {
        final long consensusTimestamp = domainBuilder.timestamp();
        final long childTimestamp = consensusTimestamp + 2L;
        final long otherTimestamp = consensusTimestamp + 3L;
        final long contractId = domainBuilder.entityId().getId();
        final long createdId = domainBuilder.entityId().getId();
        // Transfers before the transaction are part of the balance before it
        persistTransfer(consensusTimestamp - 1L, contractId, -1L);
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
        domainBuilder
                .cryptoTransfer()
                .customize(ct -> ct.amount(7L)
                        .consensusTimestamp(consensusTimestamp)
                        .errata(ErrataType.DELETE)
                        .payerAccountId(EntityId.of(PAYER_ACCOUNT_ID)))
                .persist();

        assertThat(accountBalanceRepository.findBalanceChanges(
                        consensusTimestamp, consensusTimestamp + MAX_FOLLOWING_CHILD_RECORDS, PAYER_ACCOUNT_ID))
                .containsExactlyInAnyOrder(new BalanceChange(contractId, -40L), new BalanceChange(createdId, 30L));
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

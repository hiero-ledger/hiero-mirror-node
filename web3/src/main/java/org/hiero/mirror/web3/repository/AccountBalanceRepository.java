// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_HISTORICAL;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ACCOUNT_BALANCE;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface AccountBalanceRepository extends CrudRepository<AccountBalance, AccountBalance.Id> {

    record AccountBalanceAmount(long accountId, long balance) {}

    record BalanceChange(long accountId, long amount) {}

    /**
     * Retrieves the account balance of a specific account at the last consensus timestamp
     * before оr equal to the provided block timestamp.
     *
     * @param accountId       the ID of the account whose balance is to be retrieved.
     * @param blockTimestamp  the block timestamp used as the upper limit to retrieve the account balance.
     *                        The method will retrieve the last account balance before or equal to this timestamp.
     * @return an Optional containing the balance if found, or an empty Optional if no matching balance
     *         entry is found before the given block timestamp.
     */
    @Query("""
                 select * from account_balance
                 where
                     account_id = :accountId and
                     consensus_timestamp <= :blockTimestamp
                 order by consensus_timestamp desc
                 limit 1
                 """)
    Optional<AccountBalance> findByIdAndTimestampLessThan(long accountId, long blockTimestamp);

    /**
     * Finds the historical account balance for a given account ID based on a specific block timestamp.
     * This method calculates the historical balance by summing the crypto transfers and adding the sum to the initial balance
     * found at a timestamp less than the given block timestamp. If no account_balance is found for the given account_id
     * and consensus timestamp, a balance of 0 will be returned.
     *
     * FYI:
     * The database insertion operates on a periodic cycle where, every X minutes, Y number of account_balance entries are dumped for
     * accounts involved in crypto_transfers. This cycle includes entries for those accounts, and it always includes an
     * entry for treasury account 0.0.2. The timestamp of 0.0.2 marks the beginning of a new cycle and the end of the
     * previous one.
     *
     * The algorithm used in this method involves the following steps:
     * 1. Find the latest balance snapshot timestamp of treasury account 0.0.2 at or before blockTimestamp. This works because
     *    the design ensures that treasury account's balance info is never deduplicated, and there will be a row for the
     *    account in every snapshot. Let's call this timestamp balanceSnapshotTimestamp.
     * 2. Find the latest balance of the specified accountId in the range (balanceSnapshotTimestamp - 31 days, balanceSnapshotTimestamp].
     * 3. Sum the crypto transfers that occurred between the balance snapshot timestamp and the given block timestamp for the
     *    specified accountId. Exclude transfers with errata 'DELETE'.
     * 4. Calculate the historical balance by adding the balance found at step 2 to the sum calculated at step 3.
     *
     * @param accountId       the ID of the account.
     * @param blockTimestamp  the block timestamp used to filter the results.
     * @return an Optional containing the historical balance at the specified timestamp.
     *         If there are no crypto transfers between the consensus_timestamp of account_balance and the block timestamp,
     *         the method will return the balance present at consensus_timestamp.
     */
    @Cacheable(cacheNames = CACHE_NAME_ACCOUNT_BALANCE, cacheManager = CACHE_MANAGER_HISTORICAL, sync = true)
    @Query("""
                    with balance_timestamp as (
                        select consensus_timestamp
                        from account_balance
                        where account_id = :treasuryAccountId and
                            consensus_timestamp > :blockTimestamp - 2678400000000000 and
                            consensus_timestamp <= :blockTimestamp
                        order by consensus_timestamp desc
                        limit 1
                    ), balance_snapshot as (
                        select ab.balance, ab.consensus_timestamp
                        from account_balance as ab
                        where account_id = :accountId and
                            ab.consensus_timestamp > (select consensus_timestamp from balance_timestamp) - 2678400000000000 and
                            ab.consensus_timestamp <= (select consensus_timestamp from balance_timestamp)
                        order by ab.consensus_timestamp desc
                        limit 1
                    ), change as (
                        select sum(amount) as amount
                        from crypto_transfer as ct
                        where ct.entity_id = :accountId and
                            ct.consensus_timestamp > coalesce((select consensus_timestamp from balance_snapshot), 0) and
                            ct.consensus_timestamp <= :blockTimestamp and
                        (ct.errata is null or ct.errata <> 'DELETE')
                    )
                    select coalesce((select balance from balance_snapshot), 0) + coalesce((select amount from change), 0)
                    """)
    Optional<Long> findHistoricalAccountBalanceUpToTimestamp(
            long accountId, long blockTimestamp, long treasuryAccountId);

    /**
     * Batched variant of {@link #findHistoricalAccountBalanceUpToTimestamp(long, long, long)}. Returns one
     * {@link AccountBalanceAmount} per account that has a snapshot and/or transfers at or before
     * {@code blockTimestamp}. Callers must treat missing IDs as balance {@code 0}.
     */
    @Query("""
                    with balance_timestamp as (
                        select consensus_timestamp
                        from account_balance
                        where account_id = :treasuryAccountId and
                            consensus_timestamp > :blockTimestamp - 2678400000000000 and
                            consensus_timestamp <= :blockTimestamp
                        order by consensus_timestamp desc
                        limit 1
                    ), balance_snapshot as (
                        select distinct on (ab.account_id)
                            ab.account_id,
                            ab.balance,
                            ab.consensus_timestamp
                        from account_balance as ab
                        inner join balance_timestamp as bt on true
                        where ab.account_id in (:accountIds) and
                            ab.consensus_timestamp > bt.consensus_timestamp - 2678400000000000 and
                            ab.consensus_timestamp <= bt.consensus_timestamp
                        order by ab.account_id, ab.consensus_timestamp desc
                    ), change as (
                        select ct.entity_id as account_id, sum(ct.amount) as amount
                        from crypto_transfer as ct
                        left join balance_snapshot as bs on bs.account_id = ct.entity_id
                        where ct.entity_id in (:accountIds) and
                            ct.consensus_timestamp > coalesce(bs.consensus_timestamp, 0) and
                            ct.consensus_timestamp <= :blockTimestamp and
                            (ct.errata is null or ct.errata <> 'DELETE')
                        group by ct.entity_id
                    )
                    select coalesce(bs.account_id, ch.account_id) as account_id,
                           coalesce(bs.balance, 0) + coalesce(ch.amount, 0) as balance
                    from balance_snapshot as bs
                    full outer join change as ch on ch.account_id = bs.account_id
                    """)
    List<AccountBalanceAmount> findHistoricalAccountBalancesUpToTimestamp(
            Collection<Long> accountIds, long blockTimestamp, long treasuryAccountId);

    /**
     * The balance changes made by the transaction at {@code consensusTimestamp}, which include value transfers and fees,
     * and by its following child records, such as the transfers of an EVM lazy create. Returns one
     * {@link BalanceChange} per account with transfers.
     *
     * <p>Following child records use the consensus timestamps right after the parent, up to
     * {@code lastChildTimestamp}. Other transactions may use timestamps in that window, so the child records are
     * identified by their {@code parent_consensus_timestamp}. The transfers and the child records share the payer of the
     * transaction, which is the Citus distribution column of both tables.
     *
     * <p>The result is pinned to an ingested transaction, so callers may cache it.
     */
    @Query("""
                    select ct.entity_id as account_id, sum(ct.amount) as amount
                    from crypto_transfer as ct
                    where ct.payer_account_id = :payerAccountId and
                        ct.consensus_timestamp >= :consensusTimestamp and
                        ct.consensus_timestamp <= :lastChildTimestamp and
                        (ct.consensus_timestamp = :consensusTimestamp or
                            ct.consensus_timestamp in (
                                select t.consensus_timestamp
                                from transaction as t
                                where t.payer_account_id = :payerAccountId and
                                    t.consensus_timestamp > :consensusTimestamp and
                                    t.consensus_timestamp <= :lastChildTimestamp and
                                    t.parent_consensus_timestamp = :consensusTimestamp
                            )) and
                        (ct.errata is null or ct.errata <> 'DELETE')
                    group by ct.entity_id
                    """)
    List<BalanceChange> findBalanceChanges(long consensusTimestamp, long lastChildTimestamp, long payerAccountId);
}

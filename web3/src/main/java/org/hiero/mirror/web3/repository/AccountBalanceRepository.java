// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_HISTORICAL;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_ACCOUNT_BALANCE;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface AccountBalanceRepository extends CrudRepository<AccountBalance, AccountBalance.Id> {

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
    @Query(value = """
                 select * from account_balance
                 where
                     account_id = :accountId and
                     consensus_timestamp <= :blockTimestamp
                 order by consensus_timestamp desc
                 limit 1
                 """, nativeQuery = true)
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
    @Query(value = """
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
                    """, nativeQuery = true)
    Optional<Long> findHistoricalAccountBalanceUpToTimestamp(
            long accountId, long blockTimestamp, long treasuryAccountId);

    /**
     * Batched balances of the given accounts right before and right after the transaction at
     * {@code consensusTimestamp}. Returns one {@code [accountId, preBalance, postBalance]} row per account that has a
     * snapshot and/or transfers at or before {@code consensusTimestamp}; callers must treat missing IDs as balance
     * {@code 0}. The pre balance is the balance up to {@code consensusTimestamp - 1}, as in
     * {@link #findHistoricalAccountBalanceUpToTimestamp(long, long, long)}, and the post balance additionally applies
     * the transfers recorded at {@code consensusTimestamp}, which include value transfers and fees. The snapshot and
     * the transfers are looked up per account with lateral joins, so that the transfers of an account are only scanned
     * from its own snapshot onwards and never over its whole history. The index on
     * {@code crypto_transfer (entity_id, consensus_timestamp)} is partial and leaves out the accounts 98 (v1 and v2)
     * and 800 (v2), so the transfers are read in two branches: the first one repeats that exclusion on
     * {@code entity_id}, without which the planner cannot use the index for an account ID that is only known per row,
     * and the second one reads the two excluded accounts by timestamp. The result is pinned to an ingested
     * transaction and cached; callers must pass a sorted array that is not modified afterwards since it is part of the
     * key.
     */
    @Cacheable(cacheNames = CACHE_NAME_ACCOUNT_BALANCE, cacheManager = CACHE_MANAGER_PRESTATE, sync = true)
    @Query(value = """
                    with balance_timestamp as (
                        select consensus_timestamp
                        from account_balance
                        where account_id = :treasuryAccountId and
                            consensus_timestamp >= :consensusTimestamp - 2678400000000000 and
                            consensus_timestamp < :consensusTimestamp
                        order by consensus_timestamp desc
                        limit 1
                    ), touched_account as (
                        select unnest(cast(:accountIds as bigint[])) as account_id
                    ), balance_snapshot as (
                        select ta.account_id, s.balance, s.consensus_timestamp
                        from touched_account as ta
                        cross join balance_timestamp as bt
                        cross join lateral (
                            select ab.balance, ab.consensus_timestamp
                            from account_balance as ab
                            where ab.account_id = ta.account_id and
                                ab.consensus_timestamp > bt.consensus_timestamp - 2678400000000000 and
                                ab.consensus_timestamp <= bt.consensus_timestamp
                            order by ab.consensus_timestamp desc
                            limit 1
                        ) as s
                    )
                    select ta.account_id,
                           coalesce(bs.balance, 0) + coalesce(ch.pre_amount, 0),
                           coalesce(bs.balance, 0) + coalesce(ch.post_amount, 0)
                    from touched_account as ta
                    left join balance_snapshot as bs on bs.account_id = ta.account_id
                    cross join lateral (
                        select sum(t.amount) filter (where t.consensus_timestamp < :consensusTimestamp) as pre_amount,
                            sum(t.amount) as post_amount
                        from (
                            select ct.amount, ct.consensus_timestamp
                            from crypto_transfer as ct
                            where ta.account_id not in (98, 800) and
                                ct.entity_id = ta.account_id and
                                ct.entity_id not in (98, 800) and
                                ct.consensus_timestamp > coalesce(bs.consensus_timestamp, 0) and
                                ct.consensus_timestamp <= :consensusTimestamp and
                                (ct.errata is null or ct.errata <> 'DELETE')
                            union all
                            select ct.amount, ct.consensus_timestamp
                            from crypto_transfer as ct
                            where ta.account_id in (98, 800) and
                                ct.entity_id = ta.account_id and
                                ct.consensus_timestamp > coalesce(bs.consensus_timestamp, 0) and
                                ct.consensus_timestamp <= :consensusTimestamp and
                                (ct.errata is null or ct.errata <> 'DELETE')
                        ) as t
                    ) as ch
                    where bs.account_id is not null or ch.post_amount is not null
                    """, nativeQuery = true)
    List<Object[]> findBalancesAroundTimestamp(Long[] accountIds, long consensusTimestamp, long treasuryAccountId);
}

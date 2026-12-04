// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TransactionRepository extends CrudRepository<Transaction, Long> {

    List<Transaction> findByPayerAccountIdAndValidStartNsOrderByConsensusTimestampAsc(
            EntityId payerAccountId, long validStartNs);

    /**
     * Returns the top-level {@code ContractCall}, {@code ContractCreate} or {@code EthereumTransaction} for a transaction
     * ID, including a scheduled {@code ContractCall} or {@code ContractCreate} executed under its {@code ScheduleCreate}'s
     * transaction ID. Duplicate transactions and child records are excluded.
     */
    @Query(value = """
            select *
            from transaction
            where payer_account_id = :payerAccountId
              and valid_start_ns = :validStartNs
              and nonce = 0
              and type in (7, 8, 50)
              and result <> 11
              and consensus_timestamp >= :consensusTimestampStart
              and (
                    consensus_timestamp <= :consensusTimestampEnd
                    or (scheduled and consensus_timestamp <= :scheduledConsensusTimestampEnd)
                  )
            order by consensus_timestamp
            limit 1
            """, nativeQuery = true)
    Optional<Transaction> findByTransactionId(
            @Param("payerAccountId") long payerAccountId,
            @Param("validStartNs") long validStartNs,
            @Param("consensusTimestampStart") long consensusTimestampStart,
            @Param("consensusTimestampEnd") long consensusTimestampEnd,
            @Param("scheduledConsensusTimestampEnd") long scheduledConsensusTimestampEnd);

    /**
     * Preceding hollow {@code CryptoCreateAccount} children use {@code parent - 1}, {@code parent - 2}, …
     * Bounded so Postgres can use {@code transaction__type_consensus_timestamp} instead of scanning
     * {@code parent_consensus_timestamp} (unindexed). Network default {@code maxPrecedingRecords} is 3.
     */
    long PRECEDING_CRYPTO_CREATE_WINDOW_NS = 10_000L;

    /**
     * Entity IDs created by successful child {@code CryptoCreateAccount} transactions of the given parent,
     * including preceding hollow-account creates. Those children share the parent's {@code payer_account_id},
     * which is the Citus distribution column of {@code transaction}.
     */
    default List<Long> findSuccessfulCryptoCreateChildEntityIds(
            final long parentConsensusTimestamp, final long payerAccountId) {
        return findSuccessfulCryptoCreateChildEntityIds(
                parentConsensusTimestamp, parentConsensusTimestamp - PRECEDING_CRYPTO_CREATE_WINDOW_NS, payerAccountId);
    }

    @Query(value = """
            select entity_id
            from transaction
            where payer_account_id = :payerAccountId
              and type = 11
              and result = 22
              and consensus_timestamp >= :consensusTimestampStart
              and consensus_timestamp <= :parentConsensusTimestamp
              and parent_consensus_timestamp = :parentConsensusTimestamp
              and entity_id is not null
            """, nativeQuery = true)
    List<Long> findSuccessfulCryptoCreateChildEntityIds(
            @Param("parentConsensusTimestamp") long parentConsensusTimestamp,
            @Param("consensusTimestampStart") long consensusTimestampStart,
            @Param("payerAccountId") long payerAccountId);

    /** Rows in one keyset page of {@link #findConsensusTimestampAtPosition}. */
    int CONSENSUS_TIMESTAMP_PAGE_SIZE = 100;

    /**
     * Consensus timestamp of the transaction at {@code position}, ordered by consensus timestamp ascending. Uses the
     * same selection and consensus window as {@link #findByTransactionId}: top-level {@code ContractCall},
     * {@code ContractCreate}, or {@code EthereumTransaction}. A scheduled execution may fall after
     * {@code consensusTimestampEnd} when it is still within {@code scheduledConsensusTimestampEnd}. Child rows,
     * non-zero nonces, duplicate results, and every other transaction type are skipped. {@code position} is
     * zero-based. Returns {@code null} when the window has fewer transactions. Reads keyset pages, each starting after
     * the last timestamp of the page before, until it reaches {@code position}.
     */
    @Nullable
    default Long findConsensusTimestampAtPosition(
            final long consensusTimestampStart,
            final long consensusTimestampEnd,
            final long scheduledConsensusTimestampEnd,
            final int position) {
        long after = consensusTimestampStart - 1;
        int remaining = position;
        while (true) {
            final var page = findConsensusTimestampsAfter(
                    after, consensusTimestampEnd, scheduledConsensusTimestampEnd, CONSENSUS_TIMESTAMP_PAGE_SIZE);
            if (remaining < page.size()) {
                return page.get(remaining);
            }
            if (page.size() < CONSENSUS_TIMESTAMP_PAGE_SIZE) {
                return null;
            }
            remaining -= page.size();
            after = page.getLast();
        }
    }

    /** Up to {@code limit} timestamps of {@link #findConsensusTimestampAtPosition} after {@code after}, ascending. */
    @Query(value = """
            select consensus_timestamp
            from transaction
            where nonce = 0
              and type in (7, 8, 50)
              and result <> 11
              and consensus_timestamp > :after
              and (
                    consensus_timestamp <= :consensusTimestampEnd
                    or (scheduled and consensus_timestamp <= :scheduledConsensusTimestampEnd)
                  )
            order by consensus_timestamp
            limit :limit
            """, nativeQuery = true)
    List<Long> findConsensusTimestampsAfter(
            @Param("after") long after,
            @Param("consensusTimestampEnd") long consensusTimestampEnd,
            @Param("scheduledConsensusTimestampEnd") long scheduledConsensusTimestampEnd,
            @Param("limit") int limit);
}

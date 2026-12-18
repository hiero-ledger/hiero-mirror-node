// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TransactionRepository extends CrudRepository<Transaction, Long> {

    /** Most rows one keyset page of {@link #findConsensusTimestampAtPosition} reads. */
    int CONSENSUS_TIMESTAMP_PAGE_SIZE = 100;

    /**
     * Following child records use {@code parent + 1}, {@code parent + 2}, … Bounded so Postgres does not scan
     * {@code parent_consensus_timestamp} (unindexed) past the parent's own records.
     */
    long FOLLOWING_CHILD_WINDOW_NS = 10_000L;

    @Query("""
            select * from transaction
            where payer_account_id = :payerAccountId and valid_start_ns = :validStartNs
            order by consensus_timestamp
            """)
    List<Transaction> findByPayerAccountIdAndValidStartNsOrderByConsensusTimestampAsc(
            EntityId payerAccountId, long validStartNs);

    /**
     * Returns the top-level {@code ContractCall}, {@code ContractCreate} or {@code EthereumTransaction} for a transaction
     * ID, including a scheduled {@code ContractCall} or {@code ContractCreate} executed under its {@code ScheduleCreate}'s
     * transaction ID. Duplicate transactions and child records are excluded.
     */
    @Query("""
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
            """)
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

    @Query("""
            select entity_id
            from transaction
            where payer_account_id = :payerAccountId
              and type = 11
              and result = 22
              and consensus_timestamp >= :consensusTimestampStart
              and consensus_timestamp <= :parentConsensusTimestamp
              and parent_consensus_timestamp = :parentConsensusTimestamp
              and entity_id is not null
            """)
    List<Long> findSuccessfulCryptoCreateChildEntityIds(
            @Param("parentConsensusTimestamp") long parentConsensusTimestamp,
            @Param("consensusTimestampStart") long consensusTimestampStart,
            @Param("payerAccountId") long payerAccountId);

    /**
     * Consensus timestamp of the transaction at {@code position} in a block, ordered by consensus timestamp ascending.
     * Counts the top-level {@code ContractCall}, {@code ContractCreate}, and {@code EthereumTransaction} transactions
     * between {@code consensusTimestampStart} and {@code consensusTimestampEnd}, both inclusive, which are the block's
     * own consensus range. Child rows, non-zero nonces, duplicate results, {@code WRONG_NONCE} results, which never
     * ran, and every other transaction type are skipped. {@code position} is zero-based. Returns {@code null} when the block has fewer transactions. Reads
     * keyset pages, each starting after the last timestamp of the page before, and never past {@code position}.
     */
    @Nullable
    default Long findConsensusTimestampAtPosition(
            final long consensusTimestampStart, final long consensusTimestampEnd, final int position) {
        long after = consensusTimestampStart - 1;
        int remaining = position;
        while (true) {
            final int limit = Math.min(remaining, CONSENSUS_TIMESTAMP_PAGE_SIZE - 1) + 1;
            final var page = findConsensusTimestampsAfter(after, consensusTimestampEnd, limit);
            if (page.size() < limit) {
                return null;
            }
            if (remaining < limit) {
                return page.getLast();
            }
            remaining -= limit;
            after = page.getLast();
        }
    }

    /** Up to {@code limit} timestamps of {@link #findConsensusTimestampAtPosition} after {@code after}, ascending. */
    @Query(value = """
            select consensus_timestamp
            from transaction
            where nonce = 0
              and type in (7, 8, 50)
              and result not in (11, 312)
              and consensus_timestamp > :after
              and consensus_timestamp <= :consensusTimestampEnd
            order by consensus_timestamp
            limit :limit
            """, nativeQuery = true)
    List<Long> findConsensusTimestampsAfter(
            @Param("after") long after,
            @Param("consensusTimestampEnd") long consensusTimestampEnd,
            @Param("limit") int limit);

    /**
     * Consensus timestamp of the last record a transaction produced: its last following child, or the transaction
     * itself when it has none. State read at this timestamp has the whole transaction applied.
     * {@code consensusTimestampEnd} is the consensus end of the transaction's block.
     */
    default long findLastRecordConsensusTimestamp(final long consensusTimestamp, final long consensusTimestampEnd) {
        return findLastRecordConsensusTimestampUpTo(
                consensusTimestamp, Math.min(consensusTimestampEnd, consensusTimestamp + FOLLOWING_CHILD_WINDOW_NS));
    }

    @Query(value = """
            select coalesce(max(consensus_timestamp), :consensusTimestamp)
            from transaction
            where consensus_timestamp > :consensusTimestamp
              and consensus_timestamp <= :consensusTimestampEnd
              and parent_consensus_timestamp = :consensusTimestamp
            """, nativeQuery = true)
    long findLastRecordConsensusTimestampUpTo(
            @Param("consensusTimestamp") long consensusTimestamp,
            @Param("consensusTimestampEnd") long consensusTimestampEnd);
}

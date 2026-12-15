// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CHILD_CREATES;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.web3.repository.projections.ChildCryptoCreate;
import org.springframework.cache.annotation.Cacheable;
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
     * Entities created by successful {@code CryptoCreateAccount} child records of the given parent with a consensus
     * timestamp in {@code [fromConsensusTimestamp, toConsensusTimestamp]}, such as hollow accounts created by a lazy
     * create. Preceding child records use the consensus timestamps right before the parent and following child records
     * the ones right after it. They share the parent's {@code payer_account_id}, which is the Citus distribution column
     * of {@code transaction}. The result is pinned to an ingested transaction and cached.
     */
    @Cacheable(cacheNames = CACHE_NAME_CHILD_CREATES, cacheManager = CACHE_MANAGER_PRESTATE, sync = true)
    @Query("""
            select new org.hiero.mirror.web3.repository.projections.ChildCryptoCreate(t.entityId, t.consensusTimestamp)
            from Transaction t
            where t.payerAccountId = :payerAccountId
              and t.consensusTimestamp >= :fromConsensusTimestamp
              and t.consensusTimestamp <= :toConsensusTimestamp
              and t.parentConsensusTimestamp = :parentConsensusTimestamp
              and t.type = 11
              and t.result = 22
              and t.entityId is not null
            """)
    List<ChildCryptoCreate> findChildCryptoCreates(
            @Param("parentConsensusTimestamp") long parentConsensusTimestamp,
            @Param("fromConsensusTimestamp") long fromConsensusTimestamp,
            @Param("toConsensusTimestamp") long toConsensusTimestamp,
            @Param("payerAccountId") EntityId payerAccountId);
}

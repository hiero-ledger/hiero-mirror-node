// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_PRESTATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CHILD_CREATES;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.web3.repository.projections.ChildCryptoCreate;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TransactionRepository extends CrudRepository<Transaction, Long> {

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
     * Entities created by successful {@code CryptoCreateAccount} child records of the given parent with a consensus
     * timestamp in {@code [fromConsensusTimestamp, toConsensusTimestamp]}. Following child records, such as hollow
     * accounts created by an EVM lazy create, use the consensus timestamps right after the parent and reference it by
     * {@code parent_consensus_timestamp}. Preceding child records, such as hollow accounts auto-created before the parent
     * executes, use the consensus timestamps right before it and may not reference it, so they are also matched by the
     * transaction ID they share with the parent: the same payer and valid start with a non-zero nonce. All of them
     * share the parent's {@code payer_account_id}, which is the Citus distribution column of {@code transaction}. The
     * result is pinned to an ingested transaction and cached.
     */
    @Cacheable(cacheNames = CACHE_NAME_CHILD_CREATES, cacheManager = CACHE_MANAGER_PRESTATE, sync = true)
    @Query("""
            select new org.hiero.mirror.web3.repository.projections.ChildCryptoCreate(t.entityId, t.consensusTimestamp)
            from Transaction t
            where t.payerAccountId = :payerAccountId
              and t.consensusTimestamp >= :fromConsensusTimestamp
              and t.consensusTimestamp <= :toConsensusTimestamp
              and t.type = 11
              and t.result = 22
              and t.entityId is not null
              and (
                    t.parentConsensusTimestamp = :parentConsensusTimestamp
                    or (
                          t.parentConsensusTimestamp is null
                          and t.consensusTimestamp < :parentConsensusTimestamp
                          and t.nonce > 0
                          and t.validStartNs = (
                              select p.validStartNs
                              from Transaction p
                              where p.consensusTimestamp = :parentConsensusTimestamp
                                and p.payerAccountId = :payerAccountId
                          )
                    )
                  )
            """)
    List<ChildCryptoCreate> findChildCryptoCreates(
            @Param("parentConsensusTimestamp") long parentConsensusTimestamp,
            @Param("fromConsensusTimestamp") long fromConsensusTimestamp,
            @Param("toConsensusTimestamp") long toConsensusTimestamp,
            @Param("payerAccountId") EntityId payerAccountId);

    /**
     * The fee accounts that take part in the transfers of the transaction at {@code consensusTimestamp}: those of
     * {@code feeAccountIds} and the node account the transaction was submitted to. Which accounts collect the fees has
     * changed over time, so only the ones with a transfer in the record of the transaction are returned. The transfers
     * and the transaction share the payer, which is the Citus distribution column of both tables.
     */
    @Query(value = """
            select distinct ct.entity_id
            from crypto_transfer as ct
            where ct.consensus_timestamp = :consensusTimestamp
              and ct.payer_account_id = :payerAccountId
              and (ct.errata is null or ct.errata <> 'DELETE')
              and (
                    ct.entity_id in (:feeAccountIds)
                    or ct.entity_id = (
                        select t.node_account_id
                        from transaction as t
                        where t.consensus_timestamp = :consensusTimestamp
                          and t.payer_account_id = :payerAccountId
                    )
                  )
            """, nativeQuery = true)
    List<Long> findFeeRecipients(
            @Param("consensusTimestamp") long consensusTimestamp,
            @Param("payerAccountId") long payerAccountId,
            @Param("feeAccountIds") Collection<Long> feeAccountIds);
}

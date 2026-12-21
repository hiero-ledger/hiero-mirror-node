// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.EthereumTransaction;
import org.hiero.mirror.web3.repository.projections.PrestateEthereumTransaction;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface EthereumTransactionRepository extends CrudRepository<EthereumTransaction, Long> {

    @Query("""
            select * from ethereum_transaction
            where consensus_timestamp = :consensusTimestamp and payer_account_id = :payerAccountId
            """)
    Optional<EthereumTransaction> findByConsensusTimestampAndPayerAccountId(
            long consensusTimestamp, EntityId payerAccountId);

    @Query("""
            select new org.hiero.mirror.web3.repository.projections.PrestateEthereumTransaction(
                e.nonce, e.chainId, e.authorizationList)
            from EthereumTransaction e
            where e.consensusTimestamp = :consensusTimestamp and e.payerAccountId = :payerAccountId
            """)
    @Nullable
    PrestateEthereumTransaction findPrestateTransaction(long consensusTimestamp, EntityId payerAccountId);
}

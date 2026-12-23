// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.Optional;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.EthereumTransaction;
import org.hiero.mirror.web3.repository.projections.PrestateEthereumTransaction;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jdbc.repository.query.Query;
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
            select nonce, chain_id, authorization_list
            from ethereum_transaction
            where consensus_timestamp = :consensusTimestamp and payer_account_id = :payerAccountId
            """)
    @Nullable
    PrestateEthereumTransaction findPrestateTransaction(long consensusTimestamp, EntityId payerAccountId);
}

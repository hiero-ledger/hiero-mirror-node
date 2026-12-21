// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.repository.projections.PrestateAction;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface ContractActionRepository extends CrudRepository<ContractAction, Long> {

    @Query("""
            select new org.hiero.mirror.web3.repository.projections.PrestateAction(
                cast(a.caller as Long),
                cast(a.recipientAccount as Long),
                cast(a.recipientContract as Long),
                a.callOperationType,
                a.callDepth)
            from ContractAction a
            where a.consensusTimestamp = :consensusTimestamp and a.payerAccountId = :payerAccountId
            order by a.index asc
            """)
    List<PrestateAction> findPrestateActions(long consensusTimestamp, EntityId payerAccountId);

    // result_data_type = 12 corresponds to ContractAction.ResultDataCase.REVERT_REASON (proto field number)
    @Query("""
            select *
            from contract_action
            where consensus_timestamp = :consensusTimestamp
              and payer_account_id = :payerAccountId
              and result_data_type = 12
              and call_type = 4
            order by index asc
            """)
    List<ContractAction> findFailedSystemActionsByConsensusTimestamp(long consensusTimestamp, long payerAccountId);
}

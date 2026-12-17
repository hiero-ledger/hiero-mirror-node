// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.test.verification.wrb.repository;

import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractStateChange;
import org.hiero.mirror.importer.repository.ContractStateChangeRepository;
import org.springframework.data.jdbc.repository.query.Query;

@WrbRepository
public interface ContractStateChangeVerificationRepository extends ContractStateChangeRepository {

    @Query("""
            select * from contract_state_change
            where consensus_timestamp <= :consensusTimestamp
            order by consensus_timestamp, contract_id, slot
            """)
    List<ContractStateChange> findAllByConsensusTimestampLessThanEqualOrderByConsensusTimestampAscContractIdAscSlotAsc(
            long consensusTimestamp);
}

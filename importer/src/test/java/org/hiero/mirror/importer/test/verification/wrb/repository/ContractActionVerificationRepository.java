// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.test.verification.wrb.repository;

import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractAction;
import org.hiero.mirror.importer.repository.ContractActionRepository;
import org.springframework.data.jdbc.repository.query.Query;

@WrbRepository
public interface ContractActionVerificationRepository extends ContractActionRepository {

    @Query("""
            select * from contract_action
            where consensus_timestamp <= :timestamp
            order by consensus_timestamp, index
            """)
    List<ContractAction> findAllByConsensusTimestampLessThanEqualOrderByConsensusTimestampAscIndexAsc(long timestamp);
}

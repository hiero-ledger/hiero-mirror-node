// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractStateChange;
import org.hiero.mirror.web3.repository.projections.PrestateStateChange;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface ContractStateChangeRepository extends CrudRepository<ContractStateChange, ContractStateChange.Id> {

    /**
     * Finds the slots a transaction touched along with the values read from them. The written values are not loaded.
     * Pages by the (contract_id, slot) primary-key order: pass a key strictly before the first row to start, then the
     * last row of the previous page.
     */
    @Query("""
            select new org.hiero.mirror.web3.repository.projections.PrestateStateChange(
                c.contractId, c.slot, c.valueRead)
            from ContractStateChange c
            where c.consensusTimestamp = :consensusTimestamp
              and (c.contractId > :contractId or (c.contractId = :contractId and c.slot > :slot))
            order by c.contractId, c.slot
            limit :limit
            """)
    List<PrestateStateChange> findByConsensusTimestamp(
            long consensusTimestamp, long contractId, byte[] slot, int limit);

    /**
     * Finds state changes where the value was actually modified (value_written differs from value_read). A null
     * value_written means the slot was only read, so such rows are excluded; a zero write is stored as an empty value.
     * Uses IS DISTINCT FROM to correctly handle a null value_read. Pages by the (contract_id, slot) primary-key order:
     * pass a key strictly before the first row to start, then the last row of the previous page.
     */
    @Query("""
            select new org.hiero.mirror.web3.repository.projections.PrestateStateChange(
                c.contractId, c.slot, c.valueRead, c.valueWritten)
            from ContractStateChange c
            where c.consensusTimestamp = :consensusTimestamp
              and c.valueWritten is not null
              and c.valueWritten is distinct from c.valueRead
              and (c.contractId > :contractId or (c.contractId = :contractId and c.slot > :slot))
            order by c.contractId, c.slot
            limit :limit
            """)
    List<PrestateStateChange> findModifiedByConsensusTimestamp(
            long consensusTimestamp, long contractId, byte[] slot, int limit);
}

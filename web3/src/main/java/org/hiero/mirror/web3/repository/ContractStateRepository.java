// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_HISTORICAL_CONTRACT_STATE;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME;

import java.util.List;
import org.hiero.mirror.common.domain.contract.ContractState;
import org.hiero.mirror.web3.state.ContractSlotValue;
import org.hiero.mirror.web3.state.ContractStateValue;
import org.jspecify.annotations.Nullable;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface ContractStateRepository extends CrudRepository<ContractState, Long> {

    @Query("select value from contract_state where contract_id = :contractId and slot =:key")
    @Nullable
    ContractStateValue findStorage(final Long contractId, final byte[] key);

    @Query("""
                    select slot, value from contract_state
                    where contract_id = :contractId
                    and slot = any(:slots)
                    """)
    List<ContractSlotValue> findStorageBatch(@Param("contractId") Long contractId, @Param("slots") byte[][] slots);

    /**
     * This method retrieves the most recent contract state storage value up to given block timestamp.
     *
     * <p>The method queries contract_state_change table for the most recent contract state storage value
     * before or equal to the specified block timestamp.
     *
     * <p>The result of the query is then ordered by timestamp in descending order
     * to get the most recent value.
     *
     * @param id             The ID of the contract.
     * @param slot           The slot in the contract's storage.
     * @param blockTimestamp The block timestamp up to which to retrieve the storage value.
     * @return The storage value if found, or null if not.
     */
    @Cacheable(cacheNames = CACHE_NAME, cacheManager = CACHE_MANAGER_HISTORICAL_CONTRACT_STATE, sync = true)
    @Query("""
            select
                coalesce(value_written, value_read) as value
            from contract_state_change
            where contract_id = :id
            and slot = :slot
            and consensus_timestamp <= :blockTimestamp
            and nested is false
            order by consensus_timestamp desc
            limit 1
            """)
    @Nullable
    ContractStateValue findStorageByBlockTimestamp(long id, byte[] slot, long blockTimestamp);
}

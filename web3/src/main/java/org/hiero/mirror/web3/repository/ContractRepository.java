// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_CONTRACT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CONTRACT;

import java.util.Collection;
import java.util.List;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.web3.state.ContractRuntimeBytecode;
import org.jspecify.annotations.Nullable;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface ContractRepository extends CrudRepository<Contract, Long> {

    @Cacheable(
            cacheNames = CACHE_NAME_CONTRACT,
            cacheManager = CACHE_MANAGER_CONTRACT,
            unless = "@spelHelper.isNullOrEmpty(#result)")
    // A NULL bytecode returns no row, so a null result isn't cached, matching the former Optional<byte[]>
    @Query("select runtime_bytecode from contract where id = :contractId and runtime_bytecode is not null")
    @Nullable
    ContractRuntimeBytecode findRuntimeBytecode(final Long contractId);

    @Query("""
                    with active_contracts as (
                        (
                            select id
                            from entity
                            where id in (:contractIds)
                              and lower(timestamp_range) <= :consensusTimestamp
                              and deleted is not true
                              and type = 'CONTRACT'
                        )
                        union all
                        (
                            select id
                            from entity_history
                            where id in (:contractIds)
                              and lower(timestamp_range) <= :consensusTimestamp
                              and deleted is not true
                              and type = 'CONTRACT'
                        )
                    )
                    select c.*
                    from contract c
                    inner join active_contracts ac on ac.id = c.id
                    where c.runtime_bytecode is not null
                    """)
    List<Contract> findByIdsAndConsensusTimestamp(
            @Param("contractIds") final Collection<Long> contractIds,
            @Param("consensusTimestamp") long consensusTimestamp);
}

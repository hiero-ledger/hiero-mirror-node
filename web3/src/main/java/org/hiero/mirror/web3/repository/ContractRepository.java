// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_CONTRACT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CONTRACT;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.web3.repository.projections.ContractBytecode;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface ContractRepository extends CrudRepository<Contract, Long> {

    @Cacheable(
            cacheNames = CACHE_NAME_CONTRACT,
            cacheManager = CACHE_MANAGER_CONTRACT,
            unless = "@spelHelper.isNullOrEmpty(#result)")
    @Query(value = "select runtime_bytecode from contract where id = :contractId", nativeQuery = true)
    Optional<byte[]> findRuntimeBytecode(final Long contractId);

    /**
     * Batched variant of {@link #findRuntimeBytecode(Long)} that only selects the runtime bytecode. Runtime bytecode
     * is immutable for a contract ID, so callers may share the results with the contract cache.
     */
    @Query("""
            select new org.hiero.mirror.web3.repository.projections.ContractBytecode(c.id, c.runtimeBytecode)
            from Contract c
            where c.id in :contractIds and c.runtimeBytecode is not null
            """)
    List<ContractBytecode> findRuntimeBytecodes(@Param("contractIds") Collection<Long> contractIds);
}

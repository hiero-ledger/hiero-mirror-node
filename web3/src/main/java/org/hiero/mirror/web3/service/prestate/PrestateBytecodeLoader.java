// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_CONTRACT;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CONTRACT;

import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.repository.ContractRepository;
import org.hiero.mirror.web3.state.ContractRuntimeBytecode;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;

/**
 * Loads the runtime bytecode of the contracts of a prestate response.
 */
@Named
@RequiredArgsConstructor
@NullMarked
final class PrestateBytecodeLoader {

    @Qualifier(CACHE_MANAGER_CONTRACT)
    private final CacheManager contractCacheManager;

    private final ContractRepository contractRepository;
    private final PrestateProperties prestateProperties;

    /**
     * Loads the runtime bytecode of the contracts, sharing the contract cache of the EVM. Runtime bytecode is immutable
     * for a contract ID, so cached entries are served as is and only the misses are loaded, in a single query. The
     * entries must be of the type that {@link ContractRepository#findRuntimeBytecode(Long)} caches.
     */
    Map<Long, byte[]> load(final Set<Long> contractIds) {
        final var cache =
                Objects.requireNonNull(contractCacheManager.getCache(CACHE_NAME_CONTRACT), CACHE_NAME_CONTRACT);
        final var bytecodes = HashMap.<Long, byte[]>newHashMap(contractIds.size());
        final var misses = new ArrayList<Long>();
        for (final var contractId : contractIds) {
            final var cached = cache.get(contractId, ContractRuntimeBytecode.class);
            if (cached != null) {
                bytecodes.put(contractId, cached.getRuntimeBytecode());
            } else {
                misses.add(contractId);
            }
        }

        if (!misses.isEmpty()) {
            for (final var contract : contractRepository.findRuntimeBytecodes(misses)) {
                final var runtimeBytecode = contract.runtimeBytecode();
                bytecodes.put(contract.id(), runtimeBytecode);
                if (runtimeBytecode.length > 0) {
                    cache.put(contract.id(), new ContractRuntimeBytecode(runtimeBytecode));
                }
            }
        }

        final int maxBytecodeBytes = prestateProperties.getMaxBytecodeBytes();
        long totalBytes = 0L;
        for (final var bytecode : bytecodes.values()) {
            totalBytes += bytecode.length;
            if (totalBytes > maxBytecodeBytes) {
                throw new InvalidParametersException("Prestate bytecode exceeds maximum allowed size");
            }
        }
        return bytecodes;
    }
}

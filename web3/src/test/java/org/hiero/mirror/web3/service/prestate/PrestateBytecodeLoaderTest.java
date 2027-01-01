// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_NAME_CONTRACT;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.repository.ContractRepository;
import org.hiero.mirror.web3.repository.projections.ContractBytecode;
import org.hiero.mirror.web3.state.ContractRuntimeBytecode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

@ExtendWith(MockitoExtension.class)
final class PrestateBytecodeLoaderTest {

    private static final long CONTRACT_ID_1 = 1001L;
    private static final long CONTRACT_ID_2 = 1002L;
    private static final long CONTRACT_ID_3 = 1003L;

    private final CacheManager contractCacheManager = new ConcurrentMapCacheManager(CACHE_NAME_CONTRACT);

    @Mock
    private ContractRepository contractRepository;

    private final PrestateProperties prestateProperties = new PrestateProperties();

    @Test
    void loadAcceptsBytecodeOfMaximumTotalSize() {
        prestateProperties.setMaxBytecodeBytes(6);
        cache(CONTRACT_ID_1, new byte[] {1, 2, 3});
        cache(CONTRACT_ID_2, new byte[] {4, 5, 6});

        assertThat(loader().load(Set.of(CONTRACT_ID_1, CONTRACT_ID_2))).hasSize(2);
    }

    @Test
    void loadDoesNotCacheEmptyBytecode() {
        when(contractRepository.findRuntimeBytecodes(List.of(CONTRACT_ID_1)))
                .thenReturn(List.of(new ContractBytecode(CONTRACT_ID_1, new byte[0])));

        final var bytecodes = loader().load(Set.of(CONTRACT_ID_1));

        assertThat(bytecodes).containsOnlyKeys(CONTRACT_ID_1);
        assertThat(bytecodes.get(CONTRACT_ID_1)).isEmpty();
        assertThat(cachedBytecode(CONTRACT_ID_1)).isNull();
    }

    @Test
    void loadOmitsContractsWithoutBytecode() {
        when(contractRepository.findRuntimeBytecodes(List.of(CONTRACT_ID_1))).thenReturn(List.of());

        assertThat(loader().load(Set.of(CONTRACT_ID_1))).isEmpty();
        assertThat(cachedBytecode(CONTRACT_ID_1)).isNull();
    }

    @Test
    void loadQueriesOnlyCacheMissesInOneQueryAndCachesThem() {
        final var cached = new byte[] {1};
        final var loaded2 = new byte[] {2};
        final var loaded3 = new byte[] {3};
        cache(CONTRACT_ID_1, cached);
        when(contractRepository.findRuntimeBytecodes(
                        argThat(ids -> ids.size() == 2 && ids.containsAll(List.of(CONTRACT_ID_2, CONTRACT_ID_3)))))
                .thenReturn(List.of(
                        new ContractBytecode(CONTRACT_ID_2, loaded2), new ContractBytecode(CONTRACT_ID_3, loaded3)));

        final var bytecodes = loader().load(Set.of(CONTRACT_ID_1, CONTRACT_ID_2, CONTRACT_ID_3));

        assertThat(bytecodes)
                .containsOnly(
                        entry(CONTRACT_ID_1, cached), entry(CONTRACT_ID_2, loaded2), entry(CONTRACT_ID_3, loaded3));
        assertThat(cachedBytecode(CONTRACT_ID_2)).isEqualTo(new ContractRuntimeBytecode(loaded2));
        assertThat(cachedBytecode(CONTRACT_ID_3)).isEqualTo(new ContractRuntimeBytecode(loaded3));
    }

    @Test
    void loadReturnsEmptyForNoContracts() {
        assertThat(loader().load(Set.of())).isEmpty();
        verifyNoInteractions(contractRepository);
    }

    @Test
    void loadServesCachedBytecodeWithoutQuerying() {
        final var bytecode = new byte[] {1, 2};
        cache(CONTRACT_ID_1, bytecode);

        assertThat(loader().load(Set.of(CONTRACT_ID_1))).containsOnly(entry(CONTRACT_ID_1, bytecode));
        verifyNoInteractions(contractRepository);
    }

    @Test
    void loadThrowsWhenContractCacheIsMissing() {
        final var loader = new PrestateBytecodeLoader(
                new ConcurrentMapCacheManager("other"), contractRepository, prestateProperties);
        final var contractIds = Set.of(CONTRACT_ID_1);

        assertThatThrownBy(() -> loader.load(contractIds))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(CACHE_NAME_CONTRACT);
    }

    @Test
    void loadThrowsWhenTotalBytecodeExceedsMaximum() {
        prestateProperties.setMaxBytecodeBytes(5);
        cache(CONTRACT_ID_1, new byte[] {1, 2, 3});
        cache(CONTRACT_ID_2, new byte[] {4, 5, 6});
        final var loader = loader();
        final var contractIds = Set.of(CONTRACT_ID_1, CONTRACT_ID_2);

        assertThatThrownBy(() -> loader.load(contractIds))
                .isInstanceOf(InvalidParametersException.class)
                .hasMessage("Prestate bytecode exceeds maximum allowed size");
    }

    private void cache(final long contractId, final byte[] bytecode) {
        contractCacheManager.getCache(CACHE_NAME_CONTRACT).put(contractId, new ContractRuntimeBytecode(bytecode));
    }

    private ContractRuntimeBytecode cachedBytecode(final long contractId) {
        return contractCacheManager.getCache(CACHE_NAME_CONTRACT).get(contractId, ContractRuntimeBytecode.class);
    }

    private PrestateBytecodeLoader loader() {
        return new PrestateBytecodeLoader(contractCacheManager, contractRepository, prestateProperties);
    }
}

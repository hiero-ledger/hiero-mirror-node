// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.state.ContractRuntimeBytecode;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class ContractRepositoryTest extends Web3IntegrationTest {

    private final ContractRepository contractRepository;

    @Test
    void findRuntimeBytecodeSuccessfulCall() {
        Contract contract1 = domainBuilder.contract().persist();
        Contract contract2 = domainBuilder.contract().persist();
        assertThat(contractRepository.findRuntimeBytecode(contract1.getId()))
                .map(ContractRuntimeBytecode::getRuntimeBytecode)
                .get()
                .isEqualTo(contract1.getRuntimeBytecode());

        contractRepository.deleteAll();

        assertThat(contractRepository.findRuntimeBytecode(contract1.getId()))
                .map(ContractRuntimeBytecode::getRuntimeBytecode)
                .get()
                .isEqualTo(contract1.getRuntimeBytecode());
        assertThat(contractRepository.findRuntimeBytecode(contract2.getId())).isEmpty();
    }

    @Test
    void findRuntimeBytecodeNullIsNotCached() {
        final var contract =
                domainBuilder.contract().customize(c -> c.runtimeBytecode(null)).persist();
        assertThat(contractRepository.findRuntimeBytecode(contract.getId())).isEmpty();

        contractRepository.deleteAll();
        final var updated =
                domainBuilder.contract().customize(c -> c.id(contract.getId())).persist();

        assertThat(contractRepository.findRuntimeBytecode(contract.getId()))
                .map(ContractRuntimeBytecode::getRuntimeBytecode)
                .get()
                .isEqualTo(updated.getRuntimeBytecode());
    }

    @Test
    void findRuntimeBytecodeFailCall() {
        Contract contract = domainBuilder.contract().persist();
        long id = contract.getId();
        assertThat(contractRepository.findRuntimeBytecode(++id)).isEmpty();
    }

    @Test
    void findByIdsAndConsensusTimestamp() {
        final var entity = domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.CONTRACT))
                .persist();
        final var contract = domainBuilder
                .contract()
                .customize(c -> c.id(entity.getId()).initcode(domainBuilder.bytes(32)))
                .persist();
        final var timestamp = entity.getTimestampLower();

        assertThat(contractRepository.findByIdsAndConsensusTimestamp(List.of(contract.getId()), timestamp))
                .containsExactly(contract);

        assertThat(contractRepository.findByIdsAndConsensusTimestamp(List.of(contract.getId()), timestamp - 1))
                .isEmpty();
    }
}

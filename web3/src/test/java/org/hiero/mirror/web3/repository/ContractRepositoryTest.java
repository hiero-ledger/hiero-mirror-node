// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.contract.Contract;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.repository.projections.ContractBytecode;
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
                .returns(contract1.getRuntimeBytecode(), ContractRuntimeBytecode::getRuntimeBytecode);

        contractRepository.deleteAll();

        assertThat(contractRepository.findRuntimeBytecode(contract1.getId()))
                .returns(contract1.getRuntimeBytecode(), ContractRuntimeBytecode::getRuntimeBytecode);
        assertThat(contractRepository.findRuntimeBytecode(contract2.getId())).isNull();
    }

    @Test
    void findRuntimeBytecodeNullIsNotCached() {
        final var contract =
                domainBuilder.contract().customize(c -> c.runtimeBytecode(null)).persist();
        assertThat(contractRepository.findRuntimeBytecode(contract.getId())).isNull();

        contractRepository.deleteAll();
        final var updated =
                domainBuilder.contract().customize(c -> c.id(contract.getId())).persist();

        assertThat(contractRepository.findRuntimeBytecode(contract.getId()))
                .returns(updated.getRuntimeBytecode(), ContractRuntimeBytecode::getRuntimeBytecode);
    }

    @Test
    void findRuntimeBytecodeFailCall() {
        Contract contract = domainBuilder.contract().persist();
        long id = contract.getId();
        assertThat(contractRepository.findRuntimeBytecode(++id)).isNull();
    }

    @Test
    void findRuntimeBytecodes() {
        final var contract1 = domainBuilder.contract().persist();
        final var contract2 = domainBuilder
                .contract()
                .customize(c -> c.initcode(domainBuilder.bytes(32)))
                .persist();
        final var withoutBytecode =
                domainBuilder.contract().customize(c -> c.runtimeBytecode(null)).persist();
        domainBuilder.contract().persist();

        assertThat(contractRepository.findRuntimeBytecodes(
                        List.of(contract1.getId(), contract2.getId(), withoutBytecode.getId())))
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactlyInAnyOrder(
                        new ContractBytecode(contract1.getId(), contract1.getRuntimeBytecode()),
                        new ContractBytecode(contract2.getId(), contract2.getRuntimeBytecode()));
    }
}

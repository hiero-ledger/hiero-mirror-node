// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.repository.projections.PrestateContractResult;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class ContractResultRepositoryTest extends Web3IntegrationTest {

    private final ContractResultRepository contractResultRepository;

    @Test
    void findPrestateResultReturnsMatchingRow() {
        final var contractResult = domainBuilder
                .contractResult()
                .customize(c -> c.createdContractIds(List.of(domainBuilder.id())))
                .persist();

        assertThat(contractResultRepository.findPrestateResult(
                        contractResult.getConsensusTimestamp(), contractResult.getContractId()))
                .usingRecursiveComparison()
                .isEqualTo(new PrestateContractResult(
                        contractResult.getPayerAccountId(),
                        contractResult.getSenderId(),
                        contractResult.getCreatedContractIds(),
                        contractResult.getFunctionResult(),
                        contractResult.getTransactionResult()));
        assertThat(contractResultRepository.findPrestateResult(
                        contractResult.getConsensusTimestamp(), contractResult.getContractId() + 1))
                .isNull();
    }

    @Test
    void findByConsensusTimestampSuccessful() {
        var contractResult = domainBuilder.contractResult().persist();
        assertThat(contractResultRepository.findById(contractResult.getConsensusTimestamp()))
                .contains(contractResult);
    }

    @Test
    void findLatestExecutedTimestampReturnsOnlyThoseWithGasConsumed() {
        // A genuine execution has a non-null gas_consumed.
        final var executed = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(1L))
                .persist();
        // A later pre-execution failure result has no gas_consumed.
        final var notExecuted = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(2L).gasConsumed(null))
                .persist();

        final var contractIds = List.of(executed.getContractId(), notExecuted.getContractId());
        assertThat(contractResultRepository.findLatestExecutedTimestamp(List.of(1L, 2L), contractIds))
                .contains(executed.getConsensusTimestamp());
    }

    @Test
    void findLatestExecutedTimestampIgnoresZeroGasConsumed() {
        final var executed = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(1L))
                .persist();
        // A later WRONG_NONCE duplicate with a function result but no gas consumed
        final var wrongNonce = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(2L)
                        .gasConsumed(0L)
                        .gasUsed(0L)
                        .transactionResult(ResponseCodeEnum.WRONG_NONCE_VALUE))
                .persist();

        final var contractIds = List.of(executed.getContractId(), wrongNonce.getContractId());
        assertThat(contractResultRepository.findLatestExecutedTimestamp(List.of(1L, 2L), contractIds))
                .contains(executed.getConsensusTimestamp());
    }

    @Test
    void findLatestExecutedTimestampReturnsLatestWhenSeveralExecuted() {
        // When several candidates executed, the latest by consensus timestamp wins.
        final var earlier = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(1L))
                .persist();
        final var later = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(2L))
                .persist();

        assertThat(contractResultRepository.findLatestExecutedTimestamp(
                        List.of(1L, 2L), List.of(earlier.getContractId(), later.getContractId())))
                .contains(later.getConsensusTimestamp());
    }

    @Test
    void findLatestExecutedTimestampPrunesByContractId() {
        // A genuine execution excluded because its contract_id is not among the candidates (citus shard pruning).
        final var executed = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(1L))
                .persist();

        assertThat(contractResultRepository.findLatestExecutedTimestamp(
                        List.of(1L), List.of(executed.getContractId() + 1)))
                .isEmpty();
    }

    @Test
    void findLatestExecutedTimestampReturnsEmptyWhenNoneExecuted() {
        final var notExecuted = domainBuilder
                .contractResult()
                .customize(c -> c.consensusTimestamp(1L).gasConsumed(null))
                .persist();

        assertThat(contractResultRepository.findLatestExecutedTimestamp(
                        List.of(1L, 2L), List.of(notExecuted.getContractId())))
                .isEmpty();
    }
}

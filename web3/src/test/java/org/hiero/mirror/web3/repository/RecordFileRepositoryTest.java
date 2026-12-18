// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.annotation.Resource;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@RequiredArgsConstructor
class RecordFileRepositoryTest extends Web3IntegrationTest {

    private static final String HASH_64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String HASH = HASH_64 + "0".repeat(32);
    private static final String[] MAPPED_FIELDS = {"consensusEnd", "consensusStart", "hash", "index"};

    @Resource
    private JdbcClient jdbcClient;

    @Resource
    private RecordFileRepository recordFileRepository;

    @Resource
    private TransactionTemplate transactionTemplate;

    @Test
    void findEarliest() {
        final var genesisRecordFile =
                domainBuilder.recordFile().customize(f -> f.index(0L)).persist();
        domainBuilder.recordFile().persist();

        assertMapped(recordFileRepository.findEarliest(), genesisRecordFile);
    }

    @Test
    void findLatest() {
        domainBuilder.recordFile().persist();
        var latest = domainBuilder.recordFile().persist();

        assertMapped(recordFileRepository.findLatest(), latest);
    }

    @Test
    void findByIndex() {
        domainBuilder.recordFile().persist();
        var latest = domainBuilder.recordFile().persist();
        long blockNumber = latest.getIndex();

        assertMapped(recordFileRepository.findByIndex(blockNumber), latest);
    }

    @Test
    void findByIndexNotExists() {
        long nonExistentBlockNumber = 1L;
        assertThat(recordFileRepository.findByIndex(nonExistentBlockNumber)).isEmpty();
    }

    @Test
    void findByTimestamp() {
        var timestamp = domainBuilder.timestamp();
        var recordFile = domainBuilder
                .recordFile()
                .customize(r -> {
                    r.consensusStart(timestamp);
                    r.consensusEnd(timestamp + 1);
                })
                .persist();
        assertMapped(recordFileRepository.findByTimestamp(timestamp), recordFile);
    }

    @CsvSource({
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef00000000000000000000000000000000",
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    })
    @ParameterizedTest
    void findByHash(final String value) {
        final var recordFile =
                domainBuilder.recordFile().customize(r -> r.hash(HASH)).persist();

        assertMapped(recordFileRepository.findByHash(value), recordFile);
    }

    @Test
    void findByHashNotExists() {
        domainBuilder.recordFile().persist();
        assertThat(recordFileRepository.findByHash(HASH_64)).isEmpty();
    }

    @Test
    void findByHashUsesIndex() {
        transactionTemplate.executeWithoutResult(status -> {
            status.setRollbackOnly();
            // Disabling sequential scans makes the planner pick the hash index whenever the query allows it
            jdbcClient.sql("set local enable_seqscan = off").update();
            final var plan = jdbcClient
                    .sql("explain " + RecordFileRepository.FIND_BY_HASH)
                    .param("hash", HASH_64 + "%")
                    .query(String.class)
                    .list();

            // Check for an index condition rather than the index name: in v2 record_file is partitioned, and each
            // partition's index gets a generated name such as record_file_p2026_12_hash_idx
            assertThat(String.join("\n", plan)).contains("Index Cond").doesNotContain("Seq Scan");
        });
    }

    @Test
    void findLatestEmpty() {
        assertThat(recordFileRepository.findEarliest()).isEmpty();
        assertThat(recordFileRepository.findLatest()).isEmpty();
    }

    private static void assertMapped(final Optional<RecordFile> actual, final RecordFile expected) {
        assertThat(actual)
                .hasValueSatisfying(recordFile -> assertThat(recordFile)
                        .usingRecursiveComparison()
                        .comparingOnlyFields(MAPPED_FIELDS)
                        .isEqualTo(expected));
    }
}

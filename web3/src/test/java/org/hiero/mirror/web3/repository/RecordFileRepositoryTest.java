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

@RequiredArgsConstructor
class RecordFileRepositoryTest extends Web3IntegrationTest {

    private static final String HASH_64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String HASH = HASH_64 + "0".repeat(32);
    private static final String[] MAPPED_FIELDS = {"consensusEnd", "consensusStart", "hash", "index"};

    @Resource
    private RecordFileRepository recordFileRepository;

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

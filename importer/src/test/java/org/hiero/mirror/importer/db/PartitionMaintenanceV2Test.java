// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.importer.config.CacheConfiguration.CACHE_TIME_PARTITION;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.EnabledIfV2;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.util.Utility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.DataClassRowMapper;

@RequiredArgsConstructor
@EnabledIfV2
class PartitionMaintenanceV2Test extends ImporterIntegrationTest {
    private static final String GET_LATEST_PARTITIONS = """
                    select distinct on (tp.parent_table) tp.parent_table,
                                   tp.partition_column,
                                   tp.partition,
                                   tp.from_value::bigint as current_from,
                                   tp.to_value::bigint as current_to,
                                   (greatest(0, extract(
                                     epoch from (to_timestamp(tp.from_value::bigint / 1000000000.0) - ?::interval))::bigint * 1000000000)
                                   ) as previous_from
                            from time_partitions tp
                            order by tp.parent_table, tp.from_value::bigint desc
                    """;
    private static final String ACCOUNT_BALANCE_TABLE_NAME = "account_balance";

    private final @Qualifier(CACHE_TIME_PARTITION) CacheManager cacheManager;
    private final FlywayProperties flywayProperties;
    private final ImporterProperties importerProperties;
    private final PartitionMaintenance partitionMaintenance;
    private final TimePartitionService timePartitionService;

    private List<PartitionInfo> latestPartitions = new ArrayList<>();

    @BeforeEach
    void setup() {
        latestPartitions = getCurrentPartitions();
        assertThat(latestPartitions).isNotEmpty();
    }

    @AfterEach
    void cleanup() {
        importerProperties.setEndDate(Utility.MAX_INSTANT_LONG);
        // maintenance creates at most one partition per table per run, so run it until partitions are complete again
        for (int i = 0; i < 5; i++) {
            partitionMaintenance.runMaintenance();
        }
        resetCacheManager(cacheManager);
    }

    @Test
    void noPartitionsCreated() {
        partitionMaintenance.runMaintenance();
        assertThat(getCurrentPartitions()).isEqualTo(latestPartitions);
    }

    @Test
    void createsTimePartitions() {
        String dropLatestTimePartitions = latestPartitions.stream()
                .map(partitionInfo -> "drop table " + partitionInfo.partition)
                .collect(Collectors.joining(";\n"));
        ownerJdbcTemplate.execute(dropLatestTimePartitions);

        List<PartitionInfo> newLatestPartitions = getCurrentPartitions();

        assertThat(newLatestPartitions).hasSize(latestPartitions.size());

        // Verify partitions were removed
        for (var i = 0; i < latestPartitions.size(); i++) {
            var actual = newLatestPartitions.get(i);
            var expected = latestPartitions.get(i);
            assertThat(actual.currentTo).isEqualTo(expected.currentFrom);
            assertThat(actual.currentFrom).isEqualTo(expected.previousFrom);
        }
        partitionMaintenance.runMaintenance();

        // Verify partitions were re-created
        assertThat(getCurrentPartitions()).isEqualTo(latestPartitions);
    }

    @Test
    void endDateInPastWithPartitionsBehindIt() {
        // given
        var original = timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME);
        long now = DomainUtils.convertToNanosMax(Instant.now());
        // drop every partition ending after now, so the partitions lag behind an endDate which is already in the past
        original.stream()
                .filter(partition -> partition.getTimestampRange().upperEndpoint() > now)
                .forEach(partition -> ownerJdbcTemplate.execute("drop table " + partition.getName()));
        resetCacheManager(cacheManager);
        var remaining = timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME);
        assertThat(remaining).isNotEmpty().hasSizeLessThan(original.size());
        long coveredUntil = remaining.getLast().getTimestampRange().upperEndpoint();
        importerProperties.setEndDate(Instant.ofEpochSecond(0, coveredUntil));

        // when
        partitionMaintenance.runMaintenance();

        // then
        resetCacheManager(cacheManager);
        assertThat(timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME))
                .hasSizeGreaterThan(remaining.size());
    }

    @Test
    void endDateInPastWithPartitionsCoveringIt() {
        // given
        var partitions = timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME);
        ownerJdbcTemplate.execute("drop table " + partitions.getLast().getName());
        resetCacheManager(cacheManager);
        var expected = timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME);
        importerProperties.setEndDate(Instant.now().minusSeconds(60));

        // when
        partitionMaintenance.runMaintenance();

        // then
        resetCacheManager(cacheManager);
        assertThat(timePartitionService.getTimePartitions(ACCOUNT_BALANCE_TABLE_NAME))
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    private List<PartitionInfo> getCurrentPartitions() {
        return ownerJdbcTemplate.query(
                GET_LATEST_PARTITIONS,
                new DataClassRowMapper<>(PartitionInfo.class),
                flywayProperties.getPlaceholders().get("partitionTimeInterval"));
    }

    @Data
    private static class PartitionInfo {
        private String parentTable;
        private String partitionColumn;
        private String partition;
        private long currentFrom;
        private long previousFrom;
        private long currentTo;
    }
}

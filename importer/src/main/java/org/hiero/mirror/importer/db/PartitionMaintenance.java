// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.db;

import com.google.common.base.Stopwatch;
import jakarta.inject.Named;
import java.time.Instant;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.ImporterProperties;
import org.hiero.mirror.importer.config.Owner;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.scheduling.annotation.Scheduled;

@CustomLog
@Named
@RequiredArgsConstructor
public class PartitionMaintenance {

    private static final String MIN_PARTITION_COVERAGE_QUERY = """
            select min(max_to) from (
              select max(to_timestamp) as max_to from mirror_node_time_partitions group by parent
            ) t""";
    private static final String RUN_MAINTENANCE_QUERY = "call create_mirror_node_time_partitions()";

    private final ImporterProperties importerProperties;

    @Owner
    private final JdbcTemplate jdbcTemplate;

    private final PartitionProperties partitionProperties;

    @EventListener(ApplicationReadyEvent.class)
    @Retryable
    @Scheduled(cron = "${hiero.mirror.importer.db.partition.cron:0 0 0 * * ?}")
    public synchronized void runMaintenance() {
        if (!partitionProperties.isEnabled()) {
            return;
        }

        if (partitionsCoverEndDate()) {
            log.info(
                    "Skipping partition maintenance since partitions already cover endDate {}",
                    importerProperties.getEndDate());
            return;
        }

        log.info("Running partition maintenance");
        Stopwatch stopwatch = Stopwatch.createStarted();
        jdbcTemplate.execute(RUN_MAINTENANCE_QUERY);
        log.info("Partition maintenance completed successfully in {}", stopwatch);
    }

    private boolean partitionsCoverEndDate() {
        var endDate = importerProperties.getEndDate();
        if (!endDate.isBefore(Instant.now())) {
            return false;
        }

        var coveredUntil = jdbcTemplate.queryForObject(MIN_PARTITION_COVERAGE_QUERY, Long.class);
        return coveredUntil != null && coveredUntil > DomainUtils.convertToNanosMax(endDate);
    }
}

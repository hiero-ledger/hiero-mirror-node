// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity;

import java.time.Instant;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.db.TimePartitionService;
import org.jspecify.annotations.Nullable;

/**
 * Base for listeners that maintain, per entity and time partition, the span of ids and consensus timestamps a time
 * partitioned table holds, so readers can prune partitions up front.
 */
@RequiredArgsConstructor
public abstract class AbstractPartitionLookupEntityListener implements EntityListener {

    private static final long FILE_CLOSE_INTERVAL_SECS =
            StreamType.RECORD.getFileCloseInterval().toSeconds();

    private final ParserContext parserContext;
    private final String tableName;
    private final TimePartitionService timePartitionService;

    protected final boolean hasTimePartitions() {
        return !timePartitionService.getTimePartitions(tableName).isEmpty();
    }

    /**
     * Finds the name of the partition containing the consensus timestamp.
     *
     * @param consensusTimestamp The consensus timestamp of the row added to the table
     * @return The partition name, or null if no partition contains the timestamp
     */
    protected final @Nullable String findPartition(final long consensusTimestamp) {
        // round down the seconds part of the consensus timestamp to achieve better cache hit rate
        final long seconds = Instant.ofEpochSecond(0, consensusTimestamp).getEpochSecond();
        final long fromSeconds = seconds - (seconds % FILE_CLOSE_INTERVAL_SECS);
        final long fromTimestamp = DomainUtils.convertToNanosMax(fromSeconds, 0L);
        final long toTimestamp = DomainUtils.convertToNanosMax(fromSeconds + FILE_CLOSE_INTERVAL_SECS, 0L);
        final var partitions = timePartitionService.getOverlappingTimePartitions(tableName, fromTimestamp, toTimestamp);

        for (final var partition : partitions) {
            if (partition.getTimestampRange().contains(consensusTimestamp)) {
                return partition.getName();
            }
        }

        return null;
    }

    /**
     * Merges the lookup into the context.
     *
     * @param lookup The lookup of the row for a partition
     * @param idExtractor Extracts the lookup's identity, lookups with the same identity are merged
     * @param mergeFunction Merges a lookup already in the context with a new one
     */
    protected final <T> void mergeLookup(
            final T lookup, final Function<T, Object> idExtractor, final BinaryOperator<T> mergeFunction) {
        parserContext.merge(idExtractor.apply(lookup), lookup, mergeFunction);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity;

import java.time.Instant;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.db.TimePartitionService;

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
     * Merges the lookup of the partition containing the consensus timestamp, if there is one, into the context.
     *
     * @param consensusTimestamp The consensus timestamp of the row added to the table
     * @param lookupFactory Creates the lookup of the row for a partition name
     * @param idExtractor Extracts the lookup's identity, lookups with the same identity are merged
     * @param mergeFunction Merges a lookup already in the context with a new one
     */
    protected final <T> void mergeLookup(
            final long consensusTimestamp,
            final Function<String, T> lookupFactory,
            final Function<T, Object> idExtractor,
            final BinaryOperator<T> mergeFunction) {
        // round down the seconds part of the consensus timestamp to achieve better cache hit rate
        final long seconds = Instant.ofEpochSecond(0, consensusTimestamp).getEpochSecond();
        final long fromSeconds = seconds - (seconds % FILE_CLOSE_INTERVAL_SECS);
        final long fromTimestamp = DomainUtils.convertToNanosMax(fromSeconds, 0L);
        final long toTimestamp = DomainUtils.convertToNanosMax(fromSeconds + FILE_CLOSE_INTERVAL_SECS, 0L);
        final var partitions = timePartitionService.getOverlappingTimePartitions(tableName, fromTimestamp, toTimestamp);

        for (final var partition : partitions) {
            if (partition.getTimestampRange().contains(consensusTimestamp)) {
                final var lookup = lookupFactory.apply(partition.getName());
                parserContext.merge(idExtractor.apply(lookup), lookup, mergeFunction);
                return;
            }
        }
    }
}

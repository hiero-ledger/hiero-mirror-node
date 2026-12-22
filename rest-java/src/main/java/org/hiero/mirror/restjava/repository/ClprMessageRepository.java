// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard, and by a message id range, which is inclusive and computed by the service. Message ids are unique within a
 * channel, so the queries order by {@code message_id} alone.
 * <p>
 * A message id has no partition key, so reading a page needs to know which partitions of {@code clpr_message} hold it.
 * It takes two steps:
 * <ol>
 *   <li>{@link #findTimestampRanges} reads the rows of {@code clpr_message_lookup}, one per partition the channel, or
 *       the connector, has messages in, that overlap the message id range, and keeps the rows needed to fill the page.
 *   <li>{@link ClprMessageRepositoryCustom#findByTimestampRanges} reads the messages with the consensus timestamp
 *       ranges of those rows written into the query as literals, so the partitions that aren't needed are pruned when
 *       the query is planned, before any lock is taken on them.
 * </ol>
 * The importer is relied on to keep a row for every partition. A partition without a row isn't read.
 */
public interface ClprMessageRepository extends Repository<ClprMessage, ClprMessage.Id>, ClprMessageRepositoryCustom {

    /**
     * The timestamp ranges of the lookup rows needed to fill a page, in the order of the page. A row is needed if the
     * rows before it hold fewer than the limit of messages. The count of the first row in the order of the page is
     * ignored, as the message id range can cut it and retention can leave it stale. The connector id is empty for the
     * whole channel. The upper bound of a range is exclusive.
     */
    String SELECT_TIMESTAMP_RANGES = """
            select lower(timestamp_range) as timestamp_lower, upper(timestamp_range) as timestamp_upper
            from (
              select timestamp_range,
                     sum(message_count) over w - first_value(message_count) over w as before_count
              from clpr_message_lookup
              where channel_id = :channelId
                and connector_id = :connectorId -- empty for the whole channel
                and first_message_id <= :messageIdUpper
                and last_message_id >= :messageIdLower
              window w as (
                order by case when :ascending then first_message_id else -first_message_id end
                rows between unbounded preceding and 1 preceding)
            ) as t
            where before_count is null or before_count < :limit
            """;

    @Query(SELECT_TIMESTAMP_RANGES)
    List<TimestampRange> findTimestampRanges(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            boolean ascending,
            int limit);

    /** Returns a page of the channel's messages dispatched for the connector within the message id bounds, in the given order. */
    default List<ClprMessage> findByChannelIdAndConnectorIdAndMessageIdBetween(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            Direction order,
            int limit) {
        final var ranges =
                findTimestampRanges(channelId, connectorId, messageIdLower, messageIdUpper, order.isAscending(), limit);
        return ranges.isEmpty()
                ? List.of()
                : findByTimestampRanges(channelId, connectorId, messageIdLower, messageIdUpper, ranges, order, limit);
    }

    /** Returns a page of the channel's messages within the message id bounds, in the given order. */
    default List<ClprMessage> findByChannelIdAndMessageIdBetween(
            byte[] channelId, long messageIdLower, long messageIdUpper, Direction order, int limit) {
        final var ranges = findTimestampRanges(
                channelId,
                ClprMessageLookup.NO_CONNECTOR_ID,
                messageIdLower,
                messageIdUpper,
                order.isAscending(),
                limit);
        return ranges.isEmpty()
                ? List.of()
                : findByTimestampRanges(channelId, null, messageIdLower, messageIdUpper, ranges, order, limit);
    }

    /** The consensus timestamp range of a lookup row, the upper bound is exclusive. */
    record TimestampRange(long timestampLower, long timestampUpper) {}
}

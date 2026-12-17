// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard, and by a message id range, which is inclusive and computed by the service. Message ids are unique within a
 * channel, so the queries order by {@code message_id} alone. The order and limit are part of the queries.
 * <p>
 * A message id has no partition key, so reading a page needs to know which partitions of {@code clpr_message} hold it.
 * Each query is a single statement of three steps:
 * <ol>
 *   <li>{@code lookups}: the rows of {@code clpr_message_lookup}, one per partition the channel, or the connector, has
 *       messages in, that overlap the message id range. The rows of the whole channel have an empty connector id. Each
 *       row gets a {@code before_count}, the count of the rows before it in the order of the page.
 *   <li>{@code span}: the rows whose {@code before_count} is below the limit are the ones needed to fill the page, and
 *       the earliest start and the latest end of their consensus timestamp ranges are the span to read.
 *   <li>The messages within the message id range and the span. {@code clpr_message} is partitioned by consensus
 *       timestamp, so only the partitions in the span are read, and the index order and the limit stop the read early.
 * </ol>
 * The count of a channel's row is its message ids inside the range, as the message ids of a channel are consecutive.
 * The count of a connector's row is {@code message_count}, as its message ids are sparse within its channel's, and a row
 * the range cuts into isn't counted, as its count can include messages outside the range.
 * <p>
 * The importer is relied on to keep a row for every partition with an accurate count. A partition without a row isn't
 * read, and an overstated count can make a page shorter than the limit, which has no next link.
 * <p>
 * The queries differ in the direction of the page, which is part of the SQL so the index order is used, and in whether
 * they're for a connector. A connector query reads the connector's lookup rows and filters the messages by the
 * connector, which uses the partial index on {@code connector_id}. A channel query has no filter on the connector, so
 * the messages without one are included.
 */
public interface ClprMessageRepository extends Repository<ClprMessage, ClprMessage.Id> {

    /**
     * The start of the CTE selecting the partitions, followed by the direction of the page. A row's {@code before_count}
     * is the count of the rows before it. The count of a channel's row, which has an empty connector id, is its message
     * ids inside the range, as they are consecutive. The count of a connector's row is {@code message_count} if the row is
     * entirely inside the range, as a row the range cuts into can count messages outside it.
     */
    String SELECT_SPAN_START = """
            with lookups as (
              select
                lower(timestamp_range) as timestamp_lower,
                upper(timestamp_range) as timestamp_upper,
                coalesce(sum(
                  case
                    when connector_id = cast('' as bytea)
                      then least(last_message_id, :messageIdUpper) - greatest(first_message_id, :messageIdLower) + 1
                    when first_message_id >= :messageIdLower and last_message_id <= :messageIdUpper
                      then message_count
                    else 0
                  end) over (order by first_message_id\s""";

    /** The rest of the CTE, followed by the connector id of the rows, empty for the whole channel. */
    String SELECT_SPAN_MIDDLE = """
            rows between unbounded preceding and 1 preceding), 0) as before_count
              from clpr_message_lookup
              where channel_id = :channelId
              and first_message_id <= :messageIdUpper
              and last_message_id >= :messageIdLower
              and connector_id =\s""";

    /** The span's upper bound is exclusive. It's followed by the connector filter, if any, and the order. */
    String SELECT_SPAN_END = """

            ), span as (
              select min(timestamp_lower) as timestamp_lower, max(timestamp_upper) as timestamp_upper
              from lookups
              where before_count < :limit
            )
            select m.*
            from clpr_message m
            where m.channel_id = :channelId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            and m.consensus_timestamp >= (select timestamp_lower from span)
            and m.consensus_timestamp < (select timestamp_upper from span)
            """;

    /** The channel's messages, oldest first, from the lookup rows of the whole channel. */
    String SELECT_BY_CHANNEL_ASC = SELECT_SPAN_START + "asc " + SELECT_SPAN_MIDDLE + "cast('' as bytea)"
            + SELECT_SPAN_END + "order by m.message_id asc limit :limit";

    /** The channel's messages, newest first, from the lookup rows of the whole channel. */
    String SELECT_BY_CHANNEL_DESC = SELECT_SPAN_START + "desc " + SELECT_SPAN_MIDDLE + "cast('' as bytea)"
            + SELECT_SPAN_END + "order by m.message_id desc limit :limit";

    /** The messages dispatched for the connector, oldest first, from the connector's lookup rows. */
    String SELECT_BY_CONNECTOR_ASC = SELECT_SPAN_START + "asc " + SELECT_SPAN_MIDDLE + ":connectorId" + SELECT_SPAN_END
            + "and m.connector_id = :connectorId order by m.message_id asc limit :limit";

    /** The messages dispatched for the connector, newest first, from the connector's lookup rows. */
    String SELECT_BY_CONNECTOR_DESC = SELECT_SPAN_START + "desc " + SELECT_SPAN_MIDDLE + ":connectorId"
            + SELECT_SPAN_END + "and m.connector_id = :connectorId order by m.message_id desc limit :limit";

    @Query(value = SELECT_BY_CONNECTOR_ASC, nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdAsc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CONNECTOR_DESC, nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdDesc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL_ASC, nativeQuery = true)
    List<ClprMessage> findByChannelIdAsc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL_DESC, nativeQuery = true)
    List<ClprMessage> findByChannelIdDesc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    /** Returns a page of the channel's messages dispatched for the connector within the message id bounds, in the given order. */
    default List<ClprMessage> findByChannelIdAndConnectorIdAndMessageIdBetween(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            Direction order,
            int limit) {
        return order.isAscending()
                ? findByChannelIdAndConnectorIdAsc(channelId, connectorId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdAndConnectorIdDesc(channelId, connectorId, messageIdLower, messageIdUpper, limit);
    }

    /** Returns a page of the channel's messages within the message id bounds, in the given order. */
    default List<ClprMessage> findByChannelIdAndMessageIdBetween(
            byte[] channelId, long messageIdLower, long messageIdUpper, Direction order, int limit) {
        return order.isAscending()
                ? findByChannelIdAsc(channelId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdDesc(channelId, messageIdLower, messageIdUpper, limit);
    }
}

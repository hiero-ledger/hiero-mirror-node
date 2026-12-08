// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard, and, except those by message id alone, by a {@code consensus_timestamp} range, which prunes the time
 * partitions. {@code consensus_timestamp} is
 * the first sort key and {@code message_id} the second, because messages of one bundle share a timestamp. The order and limit are part of the queries. Message ids increase with the timestamp, so a message id bound narrows the same page a timestamp bound does. All bounds are inclusive and computed by the service.
 */
public interface ClprMessageRepository extends Repository<ClprMessage, ClprMessage.Id> {

    /**
     * The columns of {@code clpr_message} as {@link ClprMessageDto}, for use as a select list. A message is
     * acknowledged when its id is at most the channel's {@code acked_message_id}. Every message has a channel, so
     * queries must join {@code clpr_channel} as {@code c} on the channel id.
     */
    String MESSAGE_COLUMNS = """
            m.message_id <= c.acked_message_id as acknowledged,
            m.channel_id as channelId,
            m.connector_id as connectorId,
            m.consensus_timestamp as consensusTimestamp,
            m.message_data as messageData,
            m.message_id as messageId,
            cast(m.message_type as integer) as messageType,
            cast(m.reply_status as integer) as replyStatus,
            m.reply_to_message_id as replyToMessageId,
            m.running_hash as runningHash,
            m.sender as sender,
            m.target_application as targetApplication""";

    /**
     * The messages dispatched for a connector within the bounds, served by the
     * {@code (channel_id, connector_id, consensus_timestamp)} index.
     */
    String SELECT_BY_CONNECTOR = """
            select
            """ + MESSAGE_COLUMNS + """
            ,
            greatest(c.created_timestamp, cn.created_timestamp) as startTimestamp
            from clpr_message m
            join clpr_channel c on c.channel_id = m.channel_id
            join clpr_connector cn on cn.channel_id = m.channel_id and cn.connector_id = m.connector_id
            where m.channel_id = :channelId
            and m.connector_id = :connectorId
            """;

    /**
     * The messages within the bounds, served by the
     * {@code (channel_id, consensus_timestamp)} index.
     */
    String SELECT_BY_CHANNEL = """
            select
            """ + MESSAGE_COLUMNS + """
            ,
            c.created_timestamp as startTimestamp
            from clpr_message m
            join clpr_channel c on c.channel_id = m.channel_id
            where m.channel_id = :channelId
            """;

    /** Restricts a query to a consensus timestamp range, which prunes the time partitions. */
    String TIMESTAMP_RANGE = """
            and m.consensus_timestamp >= :lowerBound
            and m.consensus_timestamp <= :upperBound
            """;

    /** Restricts a query to a message id range. */
    String MESSAGE_ID_RANGE = """
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            """;

    @Query(
            value = SELECT_BY_CONNECTOR + TIMESTAMP_RANGE + MESSAGE_ID_RANGE
                    + "order by m.consensus_timestamp asc, m.message_id asc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdAsc(
            byte[] channelId,
            byte[] connectorId,
            long lowerBound,
            long upperBound,
            long messageIdLower,
            long messageIdUpper,
            int limit);

    @Query(
            value = SELECT_BY_CONNECTOR + TIMESTAMP_RANGE + MESSAGE_ID_RANGE
                    + "order by m.consensus_timestamp desc, m.message_id desc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdDesc(
            byte[] channelId,
            byte[] connectorId,
            long lowerBound,
            long upperBound,
            long messageIdLower,
            long messageIdUpper,
            int limit);

    @Query(
            value = SELECT_BY_CHANNEL + TIMESTAMP_RANGE + MESSAGE_ID_RANGE
                    + "order by m.consensus_timestamp asc, m.message_id asc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAsc(
            byte[] channelId, long lowerBound, long upperBound, long messageIdLower, long messageIdUpper, int limit);

    @Query(
            value = SELECT_BY_CHANNEL + TIMESTAMP_RANGE + MESSAGE_ID_RANGE
                    + "order by m.consensus_timestamp desc, m.message_id desc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdDesc(
            byte[] channelId, long lowerBound, long upperBound, long messageIdLower, long messageIdUpper, int limit);

    /**
     * The queries below look messages up by message id alone, without a timestamp range, so they scan every partition
     * of the channel. They're for requests that give a message id but no timestamp.
     */
    @Query(
            value = SELECT_BY_CONNECTOR + MESSAGE_ID_RANGE + "order by m.message_id asc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdAndMessageIdAsc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(
            value = SELECT_BY_CONNECTOR + MESSAGE_ID_RANGE + "order by m.message_id desc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdAndMessageIdDesc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL + MESSAGE_ID_RANGE + "order by m.message_id asc limit :limit", nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndMessageIdAsc(
            byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL + MESSAGE_ID_RANGE + "order by m.message_id desc limit :limit", nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndMessageIdDesc(
            byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    /** The start of a channel's message history, which is when the channel was created. */
    @Query(value = "select created_timestamp from clpr_channel where channel_id = :channelId", nativeQuery = true)
    Optional<Long> findStartTimestampByChannelId(byte[] channelId);

    /** The start of a connector's message history, which is when the later of its channel and itself was created. */
    @Query(value = """
            select greatest(c.created_timestamp, cn.created_timestamp)
            from clpr_channel c
            join clpr_connector cn on cn.channel_id = c.channel_id
            where c.channel_id = :channelId
            and cn.connector_id = :connectorId
            """, nativeQuery = true)
    Optional<Long> findStartTimestampByChannelIdAndConnectorId(byte[] channelId, byte[] connectorId);

    /** Returns the channel's messages dispatched for the connector within the bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndConnectorIdAndTimestampBetween(
            byte[] channelId,
            byte[] connectorId,
            long lowerBound,
            long upperBound,
            long messageIdLower,
            long messageIdUpper,
            Direction order,
            int limit) {
        return order.isAscending()
                ? findByChannelIdAndConnectorIdAsc(
                        channelId, connectorId, lowerBound, upperBound, messageIdLower, messageIdUpper, limit)
                : findByChannelIdAndConnectorIdDesc(
                        channelId, connectorId, lowerBound, upperBound, messageIdLower, messageIdUpper, limit);
    }

    /** Returns the channel's messages within the bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndTimestampBetween(
            byte[] channelId,
            long lowerBound,
            long upperBound,
            long messageIdLower,
            long messageIdUpper,
            Direction order,
            int limit) {
        return order.isAscending()
                ? findByChannelIdAsc(channelId, lowerBound, upperBound, messageIdLower, messageIdUpper, limit)
                : findByChannelIdDesc(channelId, lowerBound, upperBound, messageIdLower, messageIdUpper, limit);
    }

    /** Returns the channel's messages dispatched for the connector within the message id bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndConnectorIdAndMessageIdBetween(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            Direction order,
            int limit) {
        return order.isAscending()
                ? findByChannelIdAndConnectorIdAndMessageIdAsc(
                        channelId, connectorId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdAndConnectorIdAndMessageIdDesc(
                        channelId, connectorId, messageIdLower, messageIdUpper, limit);
    }

    /** Returns the channel's messages within the message id bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndMessageIdBetween(
            byte[] channelId, long messageIdLower, long messageIdUpper, Direction order, int limit) {
        return order.isAscending()
                ? findByChannelIdAndMessageIdAsc(channelId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdAndMessageIdDesc(channelId, messageIdLower, messageIdUpper, limit);
    }

    /**
     * Returns when the history of the channel's messages, or of the connector's messages when given, started. It's
     * empty when the channel or connector doesn't exist, and it doesn't depend on there being any messages.
     */
    default Optional<Long> findStartTimestamp(byte[] channelId, byte @Nullable [] connectorId) {
        return connectorId != null
                ? findStartTimestampByChannelIdAndConnectorId(channelId, connectorId)
                : findStartTimestampByChannelId(channelId);
    }
}

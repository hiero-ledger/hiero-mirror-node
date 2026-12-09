// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard, and by a message id range, which is inclusive and computed by the service. Message ids are assigned in
 * sequence per channel, so they increase with {@code consensus_timestamp}. The queries order by
 * {@code consensus_timestamp} first so they're served by the {@code (channel_id, consensus_timestamp)} index and stop
 * at the limit, and by {@code message_id} second because messages of one bundle share a timestamp. The order and limit
 * are part of the queries.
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
     * The messages dispatched for a connector, served by the {@code (channel_id, connector_id, consensus_timestamp)}
     * index.
     */
    String SELECT_BY_CONNECTOR = """
            select
            """ + MESSAGE_COLUMNS + """

            from clpr_message m
            join clpr_channel c on c.channel_id = m.channel_id
            where m.channel_id = :channelId
            and m.connector_id = :connectorId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            """;

    /** The messages of a channel, served by the {@code (channel_id, consensus_timestamp)} index. */
    String SELECT_BY_CHANNEL = """
            select
            """ + MESSAGE_COLUMNS + """

            from clpr_message m
            join clpr_channel c on c.channel_id = m.channel_id
            where m.channel_id = :channelId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            """;

    @Query(
            value = SELECT_BY_CONNECTOR + "order by m.consensus_timestamp asc, m.message_id asc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdAsc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(
            value = SELECT_BY_CONNECTOR + "order by m.consensus_timestamp desc, m.message_id desc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAndConnectorIdDesc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(
            value = SELECT_BY_CHANNEL + "order by m.consensus_timestamp asc, m.message_id asc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdAsc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    @Query(
            value = SELECT_BY_CHANNEL + "order by m.consensus_timestamp desc, m.message_id desc limit :limit",
            nativeQuery = true)
    List<ClprMessageDto> findByChannelIdDesc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    /** Returns the channel's messages dispatched for the connector within the message id bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndConnectorIdAndMessageIdBetween(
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

    /** Returns the channel's messages within the message id bounds, in the given order. */
    default List<ClprMessageDto> findByChannelIdAndMessageIdBetween(
            byte[] channelId, long messageIdLower, long messageIdUpper, Direction order, int limit) {
        return order.isAscending()
                ? findByChannelIdAsc(channelId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdDesc(channelId, messageIdLower, messageIdUpper, limit);
    }
}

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
 */
public interface ClprMessageRepository extends Repository<ClprMessage, ClprMessage.Id> {

    /** The messages dispatched for a connector. */
    String SELECT_BY_CONNECTOR = """
            select m.*
            from clpr_message m
            where m.channel_id = :channelId
            and m.connector_id = :connectorId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            """;

    /** The messages of a channel. */
    String SELECT_BY_CHANNEL = """
            select m.*
            from clpr_message m
            where m.channel_id = :channelId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            """;

    @Query(value = SELECT_BY_CONNECTOR + "order by m.message_id asc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdAsc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CONNECTOR + "order by m.message_id desc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdDesc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL + "order by m.message_id asc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAsc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_BY_CHANNEL + "order by m.message_id desc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdDesc(byte[] channelId, long messageIdLower, long messageIdUpper, int limit);

    /** Returns the channel's messages dispatched for the connector within the message id bounds, in the given order. */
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

    /** Returns the channel's messages within the message id bounds, in the given order. */
    default List<ClprMessage> findByChannelIdAndMessageIdBetween(
            byte[] channelId, long messageIdLower, long messageIdUpper, Direction order, int limit) {
        return order.isAscending()
                ? findByChannelIdAsc(channelId, messageIdLower, messageIdUpper, limit)
                : findByChannelIdDesc(channelId, messageIdLower, messageIdUpper, limit);
    }
}

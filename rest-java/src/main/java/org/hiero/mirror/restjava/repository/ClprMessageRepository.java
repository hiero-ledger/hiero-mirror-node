// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard, and by a message id range, which is inclusive and computed by the service. Message ids are unique within a
 * channel, so the queries order by {@code message_id} alone. The order and limit are part of the queries.
 * <p>
 * A message id has no partition key, so the service reads the rows of {@code clpr_message_lookup}, see
 * {@link ClprMessageLookupRepository}, and queries the messages within their consensus timestamp span, which only prunes
 * partitions.
 */
public interface ClprMessageRepository extends Repository<ClprMessage, ClprMessage.Id> {

    /**
     * The messages dispatched for a connector. The consensus timestamps only prune partitions, and the upper bound is
     * exclusive.
     */
    String SELECT_BY_CONNECTOR = """
            select m.*
            from clpr_message m
            where m.channel_id = :channelId
            and m.connector_id = :connectorId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            and m.consensus_timestamp >= :timestampLower
            and m.consensus_timestamp < :timestampUpper
            """;

    /** The messages of a channel. The consensus timestamps only prune partitions, and the upper bound is exclusive. */
    String SELECT_BY_CHANNEL = """
            select m.*
            from clpr_message m
            where m.channel_id = :channelId
            and m.message_id >= :messageIdLower
            and m.message_id <= :messageIdUpper
            and m.consensus_timestamp >= :timestampLower
            and m.consensus_timestamp < :timestampUpper
            """;

    @Query(value = SELECT_BY_CONNECTOR + "order by m.message_id asc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdAsc(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            long timestampLower,
            long timestampUpper,
            int limit);

    @Query(value = SELECT_BY_CONNECTOR + "order by m.message_id desc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAndConnectorIdDesc(
            byte[] channelId,
            byte[] connectorId,
            long messageIdLower,
            long messageIdUpper,
            long timestampLower,
            long timestampUpper,
            int limit);

    @Query(value = SELECT_BY_CHANNEL + "order by m.message_id asc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdAsc(
            byte[] channelId,
            long messageIdLower,
            long messageIdUpper,
            long timestampLower,
            long timestampUpper,
            int limit);

    @Query(value = SELECT_BY_CHANNEL + "order by m.message_id desc limit :limit", nativeQuery = true)
    List<ClprMessage> findByChannelIdDesc(
            byte[] channelId,
            long messageIdLower,
            long messageIdUpper,
            long timestampLower,
            long timestampUpper,
            int limit);
}

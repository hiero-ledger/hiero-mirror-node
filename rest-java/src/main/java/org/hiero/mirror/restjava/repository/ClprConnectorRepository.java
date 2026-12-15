// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.AbstractClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Every query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single
 * shard. {@code created_timestamp} is the sort key of the list query. All bounds are inclusive and computed by the
 * service.
 */
public interface ClprConnectorRepository extends Repository<ClprConnector, AbstractClprConnector.Id> {

    /**
     * Returns the connector's state as of the given bounds, from the current or the history table: the latest version
     * whose {@code timestamp_range} overlaps {@code [lowerBound, upperBound]}.
     * With open bounds, this is the connector's current state. Overlap uses the {@code &&} operator so the gist index
     * on {@code (channel_id, connector_id, timestamp_range)} can be used, which wrapping the column in
     * {@code lower()} or {@code upper()} prevents. The inclusive upper bound is capped just below
     * {@code Long.MAX_VALUE}, since {@code int8range(..., '[]')} overflows when it canonicalizes that value.
     */
    @Query(value = """
            select * from (
                select * from clpr_connector
                where channel_id = :channelId
                and connector_id = :connectorId
                and timestamp_range && int8range(:lowerBound, least(cast(:upperBound as bigint), 9223372036854775806), '[]')
                union all
                select * from clpr_connector_history
                where channel_id = :channelId
                and connector_id = :connectorId
                and timestamp_range && int8range(:lowerBound, least(cast(:upperBound as bigint), 9223372036854775806), '[]')
            ) as c
            order by c.timestamp_range desc
            limit 1
            """, nativeQuery = true)
    List<ClprConnector> findByChannelIdAndConnectorIdAndTimestampBetween(
            byte[] channelId, byte[] connectorId, long lowerBound, long upperBound);

    /** Selects the channel's connectors whose creation timestamp is within the bounds. */
    String SELECT_ALL_CONNECTORS = """
            select * from clpr_connector
            where channel_id = :channelId
            and created_timestamp >= :lowerBound
            and created_timestamp <= :upperBound
            """;

    @Query(value = SELECT_ALL_CONNECTORS + "order by created_timestamp asc limit :limit", nativeQuery = true)
    List<ClprConnector> findAllAsc(byte[] channelId, long lowerBound, long upperBound, int limit);

    @Query(value = SELECT_ALL_CONNECTORS + "order by created_timestamp desc limit :limit", nativeQuery = true)
    List<ClprConnector> findAllDesc(byte[] channelId, long lowerBound, long upperBound, int limit);

    default List<ClprConnector> findAllByChannelIdAndCreatedTimestampBetween(
            byte[] channelId, long lowerBound, long upperBound, Direction order, int limit) {
        return order.isAscending()
                ? findAllAsc(channelId, lowerBound, upperBound, limit)
                : findAllDesc(channelId, lowerBound, upperBound, limit);
    }
}

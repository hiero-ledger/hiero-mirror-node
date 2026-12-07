// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.AbstractClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.jspecify.annotations.Nullable;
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
     * whose {@code timestamp_range} overlaps {@code [lowerBound, upperBound]}, then filtered by {@code deleted} if
     * given. With open bounds, this is the connector's current state. Overlap is expressed with explicit comparisons
     * rather than {@code int8range(..., '[]')}, which overflows when the service passes {@code Long.MAX_VALUE} as an
     * open upper bound.
     */
    @Query(value = """
            select * from (
                select * from (
                    select * from clpr_connector
                    where channel_id = :channelId
                    and connector_id = :connectorId
                    and lower(timestamp_range) <= :upperBound
                    and (upper(timestamp_range) is null or upper(timestamp_range) > :lowerBound)
                    union all
                    select * from clpr_connector_history
                    where channel_id = :channelId
                    and connector_id = :connectorId
                    and lower(timestamp_range) <= :upperBound
                    and (upper(timestamp_range) is null or upper(timestamp_range) > :lowerBound)
                ) as v
                order by v.timestamp_range desc
                limit 1
            ) as c
            where cast(:deleted as boolean) is null or coalesce(c.deleted, false) = cast(:deleted as boolean)
            """, nativeQuery = true)
    List<ClprConnector> findByChannelIdAndConnectorIdAndTimestampBetween(
            byte[] channelId, byte[] connectorId, long lowerBound, long upperBound, @Nullable Boolean deleted);

    /** Selects the channel's connectors whose creation timestamp is within the bounds. */
    String SELECT_ALL_CONNECTORS = """
            select * from clpr_connector
            where channel_id = :channelId
            and created_timestamp >= :lowerBound
            and created_timestamp <= :upperBound
            and (cast(:deleted as boolean) is null or coalesce(deleted, false) = cast(:deleted as boolean))
            """;

    @Query(value = SELECT_ALL_CONNECTORS + "order by created_timestamp asc limit :limit", nativeQuery = true)
    List<ClprConnector> findAllAsc(
            byte[] channelId, long lowerBound, long upperBound, @Nullable Boolean deleted, int limit);

    @Query(value = SELECT_ALL_CONNECTORS + "order by created_timestamp desc limit :limit", nativeQuery = true)
    List<ClprConnector> findAllDesc(
            byte[] channelId, long lowerBound, long upperBound, @Nullable Boolean deleted, int limit);

    default List<ClprConnector> findAllByChannelIdAndCreatedTimestampBetween(
            byte[] channelId, long lowerBound, long upperBound, @Nullable Boolean deleted, Direction order, int limit) {
        return order.isAscending()
                ? findAllAsc(channelId, lowerBound, upperBound, deleted, limit)
                : findAllDesc(channelId, lowerBound, upperBound, deleted, limit);
    }
}

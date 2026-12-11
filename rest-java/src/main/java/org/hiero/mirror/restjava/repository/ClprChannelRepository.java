// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Queries filtered by {@code channel_id}, the distribution column in {@code v2}, route to a single shard. The others
 * scatter-gather across all shards. {@code created_timestamp} is unique per channel, so it's the sole sort key. All
 * bounds are inclusive and computed by the service.
 */
public interface ClprChannelRepository extends Repository<ClprChannel, byte[]> {

    String SELECT_CHANNELS = """
            select * from clpr_channel
            where created_timestamp >= :lowerBound
            and created_timestamp <= :upperBound
            and (cast(:status as integer) is null or status = cast(:status as integer))
            """;

    /**
     * Returns the channel's state as of the given bounds, from the current or the history table: the latest version
     * whose {@code timestamp_range} overlaps {@code [lowerBound, upperBound]}, then filtered by {@code status} if
     * given. The history table is created {@code like clpr_channel}, so both selects have the same columns, and a
     * channel's timestamp ranges never overlap. Overlap uses the {@code &&} operator so the gist
     * index on {@code (channel_id, timestamp_range)} can be used, which wrapping the column in {@code lower()} or
     * {@code upper()} prevents. The inclusive upper bound is capped just below {@code Long.MAX_VALUE}, since
     * {@code int8range(..., '[]')} overflows when it canonicalizes that value.
     */
    @Query(value = """
            select * from (
                select * from (
                    select * from clpr_channel
                    where channel_id = :channelId
                    and timestamp_range && int8range(:lowerBound, least(cast(:upperBound as bigint), 9223372036854775806), '[]')
                    union all
                    select * from clpr_channel_history
                    where channel_id = :channelId
                    and timestamp_range && int8range(:lowerBound, least(cast(:upperBound as bigint), 9223372036854775806), '[]')
                ) as v
                order by lower(v.timestamp_range) desc
                limit 1
            ) as c
            where cast(:status as integer) is null or c.status = cast(:status as integer)
            """, nativeQuery = true)
    List<ClprChannel> findByChannelIdAndTimestampBetween(
            byte[] channelId, long lowerBound, long upperBound, @Nullable Integer status);

    @Query(value = SELECT_CHANNELS + "order by created_timestamp asc limit :limit", nativeQuery = true)
    List<ClprChannel> findAllAsc(long lowerBound, long upperBound, @Nullable Integer status, int limit);

    @Query(value = SELECT_CHANNELS + "order by created_timestamp desc limit :limit", nativeQuery = true)
    List<ClprChannel> findAllDesc(long lowerBound, long upperBound, @Nullable Integer status, int limit);

    default List<ClprChannel> findAllByCreatedTimestampBetween(
            long lowerBound, long upperBound, @Nullable Integer status, Direction order, int limit) {
        return order.isAscending()
                ? findAllAsc(lowerBound, upperBound, status, limit)
                : findAllDesc(lowerBound, upperBound, status, limit);
    }
}

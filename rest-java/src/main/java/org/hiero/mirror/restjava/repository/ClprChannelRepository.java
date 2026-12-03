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

    /**
     * The columns shared by {@code clpr_channel} and {@code clpr_channel_history}, so the two can be selected through
     * the same list regardless of their physical column order.
     */
    String CHANNEL_COLUMNS = """
            acked_message_id,
            chain_id,
            channel_context,
            channel_id,
            config_proof_bytes,
            created_timestamp,
            endpoint_manifest,
            endpoint_manifest_proof_bytes,
            endpoint_manifest_proof_timestamp,
            endpoint_manifest_version,
            last_config_timestamp,
            next_message_id,
            peer_config_timestamp,
            peer_manifest_recovered,
            peer_max_gas_per_message,
            peer_max_local_endpoints,
            peer_max_message_payload_bytes,
            peer_max_messages_per_bundle,
            peer_max_peer_endpoints,
            peer_max_queue_depth,
            peer_max_sync_bytes,
            peer_verifier,
            received_message_id,
            received_running_hash,
            salt,
            sent_running_hash,
            status,
            timestamp_range,
            trust_anchor,
            trust_anchor_id,
            verifier_contract_id,
            verifier_fingerprint
            """;

    String SELECT_CHANNELS = """
            select * from clpr_channel
            where created_timestamp >= :lowerBound
            and created_timestamp <= :upperBound
            and (cast(:status as integer) is null or status = cast(:status as integer))
            """;

    /**
     * Returns the channel's state as of the given bounds, from the current or the history table: the latest version
     * whose {@code timestamp_range} overlaps {@code [lowerBound, upperBound]}, then filtered by {@code status} if
     * given. Both tables are selected through the same explicit column list, so their physical column order doesn't
     * matter, and a channel's timestamp ranges never overlap. Overlap is
     * expressed with explicit comparisons rather than {@code int8range(..., '[]')}, which overflows when the service
     * passes {@code Long.MAX_VALUE} as an open upper bound.
     */
    @Query(value = """
            select * from (
                select * from (
                    select
            """ + CHANNEL_COLUMNS + """
                    from clpr_channel
                    where channel_id = :channelId
                    and lower(timestamp_range) <= :upperBound
                    and (upper(timestamp_range) is null or upper(timestamp_range) > :lowerBound)
                    union all
                    select
            """ + CHANNEL_COLUMNS + """
                    from clpr_channel_history
                    where channel_id = :channelId
                    and lower(timestamp_range) <= :upperBound
                    and (upper(timestamp_range) is null or upper(timestamp_range) > :lowerBound)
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

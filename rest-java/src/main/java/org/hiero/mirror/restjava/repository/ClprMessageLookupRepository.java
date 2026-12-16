// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * The rows of {@code clpr_message_lookup}, per channel, connector and {@code clpr_message} partition, which a reader
 * uses to read only the partitions that can hold a page. The rows of a whole channel have an empty connector id. Every
 * query is filtered by {@code channel_id}, the distribution column in {@code v2}, so it's routed to a single shard.
 */
public interface ClprMessageLookupRepository extends Repository<ClprMessageLookup, ClprMessageLookup.Id> {

    /**
     * The lookup rows overlapping the message id range. The rows of a channel or a connector have disjoint message id
     * ranges, as message ids increase with consensus timestamps.
     */
    String SELECT_LOOKUPS = """
            select *
            from clpr_message_lookup
            where channel_id = :channelId
            and connector_id = :connectorId
            and first_message_id <= :messageIdUpper
            and last_message_id >= :messageIdLower
            """;

    /** All the lookup rows overlapping the message id range, in no particular order. */
    @Query(value = SELECT_LOOKUPS, nativeQuery = true)
    List<ClprMessageLookup> findLookups(byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper);

    @Query(value = SELECT_LOOKUPS + "order by first_message_id asc limit :limit", nativeQuery = true)
    List<ClprMessageLookup> findLookupsAsc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);

    @Query(value = SELECT_LOOKUPS + "order by first_message_id desc limit :limit", nativeQuery = true)
    List<ClprMessageLookup> findLookupsDesc(
            byte[] channelId, byte[] connectorId, long messageIdLower, long messageIdUpper, int limit);
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.hiero.mirror.restjava.jooq.domain.Tables.CLPR_MESSAGE;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.noCondition;

import jakarta.inject.Named;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.repository.ClprMessageRepository.TimestampRange;
import org.jooq.DSLContext;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;

@Named
@RequiredArgsConstructor
class ClprMessageRepositoryCustomImpl implements ClprMessageRepositoryCustom {

    private final DSLContext dslContext;

    @Override
    public List<ClprMessage> findByTimestampRanges(
            final byte[] channelId,
            final byte @Nullable [] connectorId,
            final long messageIdLower,
            final long messageIdUpper,
            final List<TimestampRange> ranges,
            final Direction order,
            final int limit) {
        // The timestamps are inlined as literals so the partitions are pruned at planning time. They'd only be pruned
        // when the plan starts if they were bind parameters, and a cached generic plan locks every partition it has.
        // Half-open pairs are what lets the partitions be matched, an array of ranges isn't pruned
        var timestamps = noCondition();
        for (final var range : ranges) {
            timestamps = timestamps.or(CLPR_MESSAGE
                    .CONSENSUS_TIMESTAMP
                    .ge(inline(range.timestampLower()))
                    .and(CLPR_MESSAGE.CONSENSUS_TIMESTAMP.lt(inline(range.timestampUpper()))));
        }

        return dslContext
                .selectFrom(CLPR_MESSAGE)
                .where(CLPR_MESSAGE.CHANNEL_ID.eq(channelId))
                .and(CLPR_MESSAGE.MESSAGE_ID.between(messageIdLower, messageIdUpper))
                .and(timestamps)
                .and(connectorId != null ? CLPR_MESSAGE.CONNECTOR_ID.eq(connectorId) : noCondition())
                .orderBy(order.isAscending() ? CLPR_MESSAGE.MESSAGE_ID.asc() : CLPR_MESSAGE.MESSAGE_ID.desc())
                .limit(limit)
                .fetchInto(ClprMessage.class);
    }
}

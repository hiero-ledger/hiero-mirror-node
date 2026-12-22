// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.repository.ClprMessageRepository.TimestampRange;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;

public interface ClprMessageRepositoryCustom {

    /**
     * Returns a page of the channel's messages within the message id bounds and the consensus timestamp ranges, in the
     * given order. The ranges are written into the query as literals, so the partitions outside them are pruned when
     * the query is planned, and a message has to be in any of them. The ranges must not be empty.
     *
     * @param connectorId the connector to filter the messages by, or null to include the messages without one
     */
    List<ClprMessage> findByTimestampRanges(
            byte[] channelId,
            byte @Nullable [] connectorId,
            long messageIdLower,
            long messageIdUpper,
            List<TimestampRange> ranges,
            Direction order,
            int limit);
}

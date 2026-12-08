// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.clpr;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Range;
import jakarta.persistence.Entity;
import jakarta.persistence.IdClass;
import java.io.Serial;
import java.io.Serializable;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.hiero.mirror.common.domain.UpsertColumn;
import org.hiero.mirror.common.domain.Upsertable;

/**
 * For a channel and a {@code clpr_message} partition, the span of message ids and consensus timestamps stored in that
 * partition. A message id has no partition key, so readers use this to select only the partitions that can hold a
 * given message id range.
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE) // For builder
@Builder(toBuilder = true)
@Data
@Entity
@IdClass(ClprMessageLookup.Id.class)
@NoArgsConstructor
@Upsertable
public class ClprMessageLookup {

    private static final String COALESCE_RANGE = "int8range(coalesce(lower(e_{0}), lower({0})), upper({0}))";

    @jakarta.persistence.Id
    @ToString.Exclude
    private byte[] channelId;

    @UpsertColumn(coalesce = COALESCE_RANGE)
    private Range<Long> messageIdRange;

    @jakarta.persistence.Id
    private String partition;

    @UpsertColumn(coalesce = COALESCE_RANGE)
    private Range<Long> timestampRange;

    public static ClprMessageLookup from(final String partition, final ClprMessage message) {
        final long messageId = message.getMessageId();
        final long timestamp = message.getConsensusTimestamp();
        return ClprMessageLookup.builder()
                .channelId(message.getChannelId())
                .messageIdRange(Range.closedOpen(messageId, messageId + 1))
                .partition(partition)
                .timestampRange(Range.closedOpen(timestamp, timestamp + 1))
                .build();
    }

    @JsonIgnore
    public Id getId() {
        final var id = new Id();
        id.setChannelId(channelId);
        id.setPartition(partition);
        return id;
    }

    @Data
    public static class Id implements Serializable {
        @Serial
        private static final long serialVersionUID = 4180316093215270458L;

        private byte[] channelId;
        private String partition;
    }
}

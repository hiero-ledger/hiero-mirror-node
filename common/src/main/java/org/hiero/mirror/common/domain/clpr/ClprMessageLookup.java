// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.clpr;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Range;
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
import org.springframework.data.annotation.AccessType;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.Embedded;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;

/**
 * For a channel, optionally a connector, and a {@code clpr_message} partition, the first and last message id, the
 * message count and the consensus timestamp span of the messages stored in that partition. A message id has no
 * partition key, so readers use this to select only the partitions that can hold the requested messages.
 * <p>
 * The lookup of a whole channel has an empty {@code connectorId}, and a Data message also updates the lookup of its
 * connector. A connector's message ids are sparse within its channel's, so the count is what lets readers know how many
 * partitions to read to fill a page. The message ids and the timestamp are split from a range so that the frequently
 * updated columns aren't indexed, which allows heap only tuple (HOT) updates.
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE) // For builder
@Builder(toBuilder = true)
@Data
@NoArgsConstructor
@Table
@Upsertable
public class ClprMessageLookup {

    /** The connector id of the lookup of a whole channel. */
    public static final byte[] NO_CONNECTOR_ID = new byte[0];

    private static final String COALESCE_COUNT = "coalesce(e_{0}, 0) + {0}";
    private static final String COALESCE_RANGE = "int8range(coalesce(lower(e_{0}), lower({0})), upper({0}))";

    @Transient
    @ToString.Exclude
    private byte[] channelId;

    @Transient
    @ToString.Exclude
    private byte[] connectorId;

    @InsertOnlyProperty
    private long firstMessageId;

    private long lastMessageId;

    @UpsertColumn(coalesce = COALESCE_COUNT)
    private long messageCount;

    @Transient
    private String partition;

    @UpsertColumn(coalesce = COALESCE_RANGE)
    private Range<Long> timestampRange;

    /** Creates the lookup of the whole channel for the message. */
    public static ClprMessageLookup forChannel(final String partition, final ClprMessage message) {
        return from(partition, message, NO_CONNECTOR_ID);
    }

    /** Creates the lookup of the message's connector. The message must have a connector. */
    public static ClprMessageLookup forConnector(final String partition, final ClprMessage message) {
        return from(partition, message, message.getConnectorId());
    }

    @AccessType(AccessType.Type.PROPERTY)
    @Embedded.Nullable
    @org.springframework.data.annotation.Id
    @JsonIgnore
    public Id getId() {
        final var id = new Id();
        id.setChannelId(channelId);
        id.setConnectorId(connectorId);
        id.setPartition(partition);
        return id;
    }

    public void setId(final Id id) {
        if (id == null) {
            return;
        }

        this.channelId = id.getChannelId();
        this.connectorId = id.getConnectorId();
        this.partition = id.getPartition();
    }

    private static ClprMessageLookup from(final String partition, final ClprMessage message, final byte[] connectorId) {
        final long messageId = message.getMessageId();
        final long timestamp = message.getConsensusTimestamp();
        return ClprMessageLookup.builder()
                .channelId(message.getChannelId())
                .connectorId(connectorId)
                .firstMessageId(messageId)
                .lastMessageId(messageId)
                .messageCount(1)
                .partition(partition)
                .timestampRange(Range.closedOpen(timestamp, timestamp + 1))
                .build();
    }

    @Data
    public static class Id implements Serializable {
        @Serial
        private static final long serialVersionUID = 4180316093215270458L;

        private byte[] channelId;
        private byte[] connectorId;
        private String partition;
    }
}

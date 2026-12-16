// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

@RequiredArgsConstructor
final class ClprMessageRepositoryTest extends RestJavaIntegrationTest {

    /** Marks a message without a connector in {@link #persistPartition}. */
    private static final byte[] NONE = new byte[0];

    /** Reads the channel's messages like the service, within the span of all the channel's lookup rows. */
    private List<ClprMessage> findByChannel(byte[] channelId, long lower, long upper, Direction order, int limit) {
        final var lookups = lookupRepository.findLookups(channelId, ClprMessageLookup.NO_CONNECTOR_ID, lower, upper);
        if (lookups.isEmpty()) {
            return List.of();
        }

        final long timestampLower = lookups.stream()
                .mapToLong(lookup -> lookup.getTimestampRange().lowerEndpoint())
                .min()
                .orElseThrow();
        final long timestampUpper = lookups.stream()
                .mapToLong(lookup -> lookup.getTimestampRange().upperEndpoint())
                .max()
                .orElseThrow();
        return order.isAscending()
                ? repository.findByChannelIdAsc(channelId, lower, upper, timestampLower, timestampUpper, limit)
                : repository.findByChannelIdDesc(channelId, lower, upper, timestampLower, timestampUpper, limit);
    }

    private final ClprMessageLookupRepository lookupRepository;
    private final ClprMessageRepository repository;

    @Test
    void findByChannelIdAndMessageIdBetweenOrderAndLimit() {
        // given
        final var channelId = domainBuilder.bytes(32);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE.getNumber());

        // when / then
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 2L);
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L);
    }

    @Test
    void findByChannelIdAndMessageIdBetweenOrdersByMessageIdWithinTimestamp() {
        // given: messages of one bundle share a timestamp
        final var channelId = domainBuilder.bytes(32);
        persist(channelId, 200L, 3L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());

        // when / then
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L, 3L);
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 2L, 1L);
        assertThat(findByChannel(channelId, 0L, 2L, Direction.DESC, 1))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L);
        assertThat(findByChannel(channelId, 2L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L, 3L);
    }

    @Test
    void findByChannelIdAndMessageIdBetweenAcrossPartitions() {
        // given: three partitions with three messages each, and another channel with the same ids
        final var channelId = domainBuilder.bytes(32);
        persistPartition(channelId, 100L, Map.of(1L, NONE, 2L, NONE, 3L, NONE));
        persistPartition(channelId, 1_000L, Map.of(4L, NONE, 5L, NONE, 6L, NONE));
        persistPartition(channelId, 10_000L, Map.of(7L, NONE, 8L, NONE, 9L, NONE));
        persistPartition(domainBuilder.bytes(32), 500L, Map.of(1L, NONE, 2L, NONE, 3L, NONE));

        // when / then: a limit crossing a partition boundary, in both orders
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 5))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 5))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(9L, 8L, 7L, 6L, 5L);

        // a range starting and ending inside partitions
        assertThat(findByChannel(channelId, 3L, 8L, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(findByChannel(channelId, 3L, 8L, Direction.DESC, 4))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(8L, 7L, 6L, 5L);

        // a range within a partition
        assertThat(findByChannel(channelId, 5L, 6L, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(5L, 6L);
    }

    @Test
    void findLookups() {
        // given: a connector active in three of the channel's partitions, and another connector
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var other = domainBuilder.bytes(32);
        persistPartition(channelId, 100L, owners(1L, 5L, connectorId, 2L, other));
        persistPartition(channelId, 1_000L, owners(6L, 10L, connectorId, 8L, other));
        persistPartition(channelId, 10_000L, owners(11L, 15L, connectorId, 14L, other));

        // when / then: only the connector's rows, with the span of its own messages, in the order
        assertThat(lookupRepository.findLookupsAsc(channelId, connectorId, 0L, Long.MAX_VALUE, 10))
                .extracting(
                        ClprMessageLookup::getFirstMessageId,
                        l -> l.getTimestampRange().lowerEndpoint(),
                        l -> l.getTimestampRange().upperEndpoint())
                .containsExactly(tuple(2L, 102L, 103L), tuple(8L, 1_008L, 1_009L), tuple(14L, 10_014L, 10_015L));
        assertThat(lookupRepository.findLookupsDesc(channelId, connectorId, 0L, Long.MAX_VALUE, 2))
                .extracting(ClprMessageLookup::getFirstMessageId)
                .containsExactly(14L, 8L);

        // the bounds select the rows overlapping them, and the limit caps them
        assertThat(lookupRepository.findLookupsAsc(channelId, connectorId, 3L, 13L, 10))
                .extracting(ClprMessageLookup::getFirstMessageId)
                .containsExactly(8L);
        assertThat(lookupRepository.findLookupsAsc(channelId, connectorId, 0L, Long.MAX_VALUE, 1))
                .extracting(ClprMessageLookup::getFirstMessageId)
                .containsExactly(2L);
        assertThat(lookupRepository.findLookupsAsc(channelId, connectorId, 16L, Long.MAX_VALUE, 10))
                .isEmpty();

        // the rows of the whole channel have an empty connector id, and are counted by messages
        assertThat(lookupRepository.findLookupsAsc(
                        channelId, ClprMessageLookup.NO_CONNECTOR_ID, 0L, Long.MAX_VALUE, 10))
                .extracting(ClprMessageLookup::getMessageCount)
                .containsExactly(5L, 5L, 5L);
    }

    @Test
    void findByChannelIdAndMessageIdBetweenWithoutLookups() {
        // given: messages without lookup rows can't be reached
        final var channelId = domainBuilder.bytes(32);
        domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(null)
                        .consensusTimestamp(100L)
                        .controlMessage(null)
                        .messageId(1L)
                        .messageType(PayloadCase.MESSAGE.getNumber()))
                .persist();

        // when / then
        assertThat(findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .isEmpty();
    }

    @Test
    void findByChannelIdAndMessageIdBetween() {
        // given
        final var channelId = domainBuilder.bytes(32);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber(), null);
        final var second = persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber(), null);
        final var third = persist(channelId, 4_000_000_000_000_000L, 3L, PayloadCase.MESSAGE.getNumber(), null);
        persist(domainBuilder.bytes(32), 300L, 2L, PayloadCase.MESSAGE.getNumber(), null); // another channel

        // when
        final var asc = findByChannel(channelId, 2L, Long.MAX_VALUE, Direction.ASC, 10);
        final var desc = findByChannel(channelId, 2L, Long.MAX_VALUE, Direction.DESC, 10);

        // then
        assertThat(asc)
                .extracting(ClprMessage::getMessageId)
                .containsExactly(second.getMessageId(), third.getMessageId());
        assertThat(desc)
                .extracting(ClprMessage::getMessageId)
                .containsExactly(third.getMessageId(), second.getMessageId());
    }

    @Test
    void findByChannelIdAndConnectorIdAsc() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var match = persist(channelId, 4_000_000_000_000_000L, 2L, PayloadCase.MESSAGE.getNumber(), connectorId);
        persist(channelId, 300L, 1L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector
        persist(channelId, 400L, 3L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector

        // when
        final var actual = repository.findByChannelIdAndConnectorIdAsc(
                channelId, connectorId, 2L, Long.MAX_VALUE, 0L, Long.MAX_VALUE, 10);

        // then
        assertThat(actual).extracting(ClprMessage::getMessageId).containsExactly(match.getMessageId());
    }

    @Test
    void findByChannelIdAndConnectorId() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var match = persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber(), connectorId);
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE_REPLY.getNumber(), null); // no connector

        // when
        final var actual = repository.findByChannelIdAndConnectorIdAsc(
                channelId, connectorId, 0L, Long.MAX_VALUE, 0L, Long.MAX_VALUE, 10);

        // then
        assertThat(actual).extracting(ClprMessage::getMessageId).containsExactly(match.getMessageId());
    }

    @Test
    void findByChannelIdReturnsResponseAndControlMessagesWithoutConnector() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var response = withLookups(domainBuilder
                .clprResponseMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(100L).messageId(1L))
                .persist());
        final var control = withLookups(domainBuilder
                .clprControlMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(200L).messageId(2L))
                .persist());

        // when
        final var actual = findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual)
                .satisfiesExactly(
                        m -> {
                            assertThat(m.getMessageId()).isEqualTo(response.getMessageId());
                            assertThat(m.getMessageType()).isEqualTo(PayloadCase.MESSAGE_REPLY.getNumber());
                            assertThat(m.getConnectorId()).isNull();
                            assertThat(m.getReplyStatus()).isEqualTo(response.getReplyStatus());
                            assertThat(m.getReplyToMessageId()).isEqualTo(response.getReplyToMessageId());
                        },
                        m -> {
                            assertThat(m.getMessageId()).isEqualTo(control.getMessageId());
                            assertThat(m.getMessageType()).isEqualTo(PayloadCase.CONTROL.getNumber());
                            assertThat(m.getConnectorId()).isNull();
                            assertThat(m.getMessageData()).isNull();
                        });
    }

    @Test
    void mapsColumns() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var message = withLookups(domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .consensusTimestamp(100L)
                        .controlMessage(null)
                        .messageId(7L)
                        .messageType(PayloadCase.MESSAGE_REPLY.getNumber())
                        .replyStatus(ClprMessageReplyStatus.APPLICATION_ERROR_VALUE)
                        .replyToMessageId(4L))
                .persist());

        // when
        final var actual = findByChannel(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).singleElement().satisfies(m -> {
            assertThat(m.getChannelId()).isEqualTo(channelId);
            assertThat(m.getConnectorId()).isEqualTo(message.getConnectorId());
            assertThat(m.getConsensusTimestamp()).isEqualTo(100L);
            assertThat(m.getMessageData()).isEqualTo(message.getMessageData());
            assertThat(m.getMessageId()).isEqualTo(7L);
            assertThat(m.getMessageType()).isEqualTo(PayloadCase.MESSAGE_REPLY.getNumber());
            assertThat(m.getReplyStatus()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR_VALUE);
            assertThat(m.getReplyToMessageId()).isEqualTo(4L);
            assertThat(m.getRunningHash()).isEqualTo(message.getRunningHash());
            assertThat(m.getSender()).isEqualTo(message.getSender());
            assertThat(m.getTargetApplication()).isEqualTo(message.getTargetApplication());
        });
    }

    private ClprMessage persist(byte[] channelId, long timestamp, long messageId, int type) {
        return persist(channelId, timestamp, messageId, type, domainBuilder.bytes(32));
    }

    private ClprMessage persist(
            byte[] channelId, long timestamp, long messageId, int type, byte @Nullable [] connectorId) {
        persistConnector(channelId, connectorId, 1L);
        return withLookups(domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(connectorId)
                        .consensusTimestamp(timestamp)
                        .controlMessage(null)
                        .messageId(messageId)
                        .messageType(type))
                .persist());
    }

    /** Message ids from first to last, owned by the other connector except for the one owned by the connector. */
    private static Map<Long, byte[]> owners(
            long first, long last, byte[] connectorId, long connectorMessageId, byte[] other) {
        final var owners = new TreeMap<Long, byte[]>();
        for (long id = first; id <= last; id++) {
            owners.put(id, id == connectorMessageId ? connectorId : other);
        }
        return owners;
    }

    /**
     * Persists a partition's messages, owned by the connector of the message id, and the lookup rows the importer
     * would keep, one for the channel and one for each connector. A message's timestamp is the start plus its id.
     */
    private void persistPartition(byte[] channelId, long timestampStart, Map<Long, byte[]> connectorIds) {
        final var perConnector = new HashMap<ByteBuffer, List<Long>>();
        final var ids = new ArrayList<>(new TreeMap<>(connectorIds).keySet());
        for (final long id : ids) {
            final var connectorId = connectorIds.get(id);
            domainBuilder
                    .clprMessage()
                    .customize(m -> m.channelId(channelId)
                            .connectorId(connectorId == NONE ? null : connectorId)
                            .consensusTimestamp(timestampStart + id)
                            .controlMessage(null)
                            .messageId(id)
                            .messageType(PayloadCase.MESSAGE.getNumber()))
                    .persist();
            if (connectorId != NONE) {
                perConnector
                        .computeIfAbsent(ByteBuffer.wrap(connectorId), k -> new ArrayList<>())
                        .add(id);
            }
        }

        final var partition = String.format("clpr_message_p%d", timestampStart);
        persistPartitionLookup(channelId, ClprMessageLookup.NO_CONNECTOR_ID, partition, ids, timestampStart);
        perConnector.forEach((connectorId, connectorIds2) ->
                persistPartitionLookup(channelId, connectorId.array(), partition, connectorIds2, timestampStart));
    }

    private void persistPartitionLookup(
            byte[] channelId, byte[] connectorId, String partition, List<Long> ids, long timestampStart) {
        final long first = ids.getFirst();
        final long last = ids.getLast();
        domainBuilder
                .clprMessageLookup()
                .customize(l -> l.channelId(channelId)
                        .connectorId(connectorId)
                        .firstMessageId(first)
                        .lastMessageId(last)
                        .messageCount(ids.size())
                        .partition(partition)
                        .timestampRange(Range.closedOpen(timestampStart + first, timestampStart + last + 1)))
                .persist();
    }

    /** The importer keeps the lookup rows of the channel and of the connector of every message, which readers use. */
    private ClprMessage withLookups(ClprMessage message) {
        persistLookup(message, ClprMessageLookup.NO_CONNECTOR_ID);
        if (message.getConnectorId() != null) {
            persistLookup(message, message.getConnectorId());
        }
        return message;
    }

    private void persistLookup(ClprMessage message, byte[] connectorId) {
        final long timestamp = message.getConsensusTimestamp();
        domainBuilder
                .clprMessageLookup()
                .customize(l -> l.channelId(message.getChannelId())
                        .connectorId(connectorId)
                        .firstMessageId(message.getMessageId())
                        .lastMessageId(message.getMessageId())
                        .messageCount(1)
                        .timestampRange(Range.closedOpen(timestamp, timestamp + 1)))
                .persist();
    }

    /** A connector's messages are only found through the connector, so it has to exist. */
    private void persistConnector(byte[] channelId, byte @Nullable [] connectorId, long createdTimestamp) {
        if (connectorId == null) {
            return;
        }

        domainBuilder
                .clprConnector()
                .customize(c -> c.channelId(channelId)
                        .connectorId(connectorId)
                        .createdTimestamp(createdTimestamp)
                        .timestampRange(Range.atLeast(createdTimestamp)))
                .persist();
    }
}

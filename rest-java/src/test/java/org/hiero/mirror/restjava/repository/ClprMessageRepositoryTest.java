// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.restjava.jooq.domain.Tables.CLPR_MESSAGE;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.jooq.DSLContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

@RequiredArgsConstructor
final class ClprMessageRepositoryTest extends RestJavaIntegrationTest {

    private final DSLContext dslContext;
    private final ClprMessageRepository repository;

    @Test
    void findByChannelIdAndMessageIdBetweenOrderAndLimit() {
        // given
        final var channelId = domainBuilder.bytes(32);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE.getNumber());

        // when / then
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 2L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L);
    }

    @Test
    void findByChannelIdAndMessageIdBetweenOrdersByMessageIdWithinTimestamp() {
        // given: messages of one bundle share a timestamp, and so a partition, which has a single lookup row
        final var channelId = domainBuilder.bytes(32);
        for (final long id : new long[] {3L, 1L, 2L}) {
            domainBuilder
                    .clprMessage()
                    .customize(m -> m.channelId(channelId)
                            .connectorId(null)
                            .consensusTimestamp(200L)
                            .controlMessage(null)
                            .messageId(id)
                            .messageType(PayloadCase.MESSAGE.getNumber()))
                    .persist();
        }
        domainBuilder
                .clprMessageLookup()
                .customize(l -> l.channelId(channelId)
                        .connectorId(ClprMessageLookup.NO_CONNECTOR_ID)
                        .firstMessageId(1L)
                        .lastMessageId(3L)
                        .messageCount(3L)
                        .timestampRange(Range.closedOpen(200L, 201L)))
                .persist();

        // when / then
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L, 3L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 2L, 1L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, 2L, Direction.DESC, 1))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 2L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L, 3L);
    }

    @Test
    void findByChannelIdAndMessageIdBetweenAcrossPartitions() {
        // given: three partitions with three messages each, and another channel with the same ids
        final var channelId = domainBuilder.bytes(32);
        persistPartition(
                channelId,
                100L,
                Map.of(
                        1L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        2L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        3L,
                        ClprMessageLookup.NO_CONNECTOR_ID));
        persistPartition(
                channelId,
                1_000L,
                Map.of(
                        4L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        5L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        6L,
                        ClprMessageLookup.NO_CONNECTOR_ID));
        persistPartition(
                channelId,
                10_000L,
                Map.of(
                        7L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        8L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        9L,
                        ClprMessageLookup.NO_CONNECTOR_ID));
        persistPartition(
                domainBuilder.bytes(32),
                500L,
                Map.of(
                        1L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        2L,
                        ClprMessageLookup.NO_CONNECTOR_ID,
                        3L,
                        ClprMessageLookup.NO_CONNECTOR_ID));

        // when / then: a limit crossing a partition boundary, in both orders
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 5))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.DESC, 5))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(9L, 8L, 7L, 6L, 5L);

        // a range starting and ending inside partitions
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 3L, 8L, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 3L, 8L, Direction.DESC, 4))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(8L, 7L, 6L, 5L);

        // a range within a partition
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 5L, 6L, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(5L, 6L);
    }

    @Test
    void findTimestampRanges() {
        // given: three partitions of three messages, the connector has a message in each
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var other = domainBuilder.bytes(32);
        persistPartition(channelId, 100L, owners(1L, 3L, connectorId, 1L, other));
        persistPartition(channelId, 1_000L, owners(4L, 6L, connectorId, 4L, other));
        persistPartition(channelId, 10_000L, owners(7L, 9L, connectorId, 7L, other));
        final var none = ClprMessageLookup.NO_CONNECTOR_ID;
        final long max = Long.MAX_VALUE;

        // when / then: the first row's count is ignored, so the second row is always included
        assertThat(repository.findTimestampRanges(channelId, none, 0L, max, false, 1))
                .containsExactlyInAnyOrder(
                        new ClprMessageRepository.TimestampRange(10_007L, 10_010L),
                        new ClprMessageRepository.TimestampRange(1_004L, 1_007L));
        assertThat(repository.findTimestampRanges(channelId, none, 0L, max, true, 1))
                .containsExactlyInAnyOrder(
                        new ClprMessageRepository.TimestampRange(101L, 104L),
                        new ClprMessageRepository.TimestampRange(1_004L, 1_007L));

        // a limit above the first row's count needs the third row
        assertThat(repository.findTimestampRanges(channelId, none, 0L, max, true, 4))
                .hasSize(3);

        // a connector's rows, and the id range restricting the rows
        assertThat(repository.findTimestampRanges(channelId, connectorId, 0L, max, true, 100))
                .hasSize(3);
        assertThat(repository.findTimestampRanges(channelId, none, 4L, 6L, true, 100))
                .containsExactly(new ClprMessageRepository.TimestampRange(1_004L, 1_007L));

        // nothing overlaps
        assertThat(repository.findTimestampRanges(channelId, none, 100L, max, true, 10))
                .isEmpty();
    }

    @Test
    void findByChannelIdAndMessageIdBetweenAfterRetention() {
        // given: three partitions of three messages, then retention deletes most of the oldest partition's messages
        // but the importer leaves its lookup row with the original count
        final var channelId = domainBuilder.bytes(32);
        final var none = ClprMessageLookup.NO_CONNECTOR_ID;
        persistPartition(channelId, 100L, Map.of(1L, none, 2L, none, 3L, none));
        persistPartition(channelId, 1_000L, Map.of(4L, none, 5L, none, 6L, none));
        persistPartition(channelId, 10_000L, Map.of(7L, none, 8L, none, 9L, none));
        dslContext
                .deleteFrom(CLPR_MESSAGE)
                .where(CLPR_MESSAGE.CHANNEL_ID.eq(channelId))
                .and(CLPR_MESSAGE.MESSAGE_ID.le(2L))
                .execute();

        // when / then: the stale count of the oldest row is ignored, so the page is still full
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 5))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(3L, 4L, 5L, 6L, 7L);
    }

    @Test
    void findByChannelIdAndConnectorIdAndMessageIdBetweenAcrossPartitions() {
        // given: a connector with one message in each of three partitions, among another connector's messages
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var other = domainBuilder.bytes(32);
        persistPartition(channelId, 100L, owners(1L, 5L, connectorId, 2L, other));
        persistPartition(channelId, 1_000L, owners(6L, 10L, connectorId, 8L, other));
        persistPartition(channelId, 10_000L, owners(11L, 15L, connectorId, 14L, other));

        // when / then: the partitions are selected by the connector's own message counts, in either order
        assertThat(repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId, connectorId, 0L, Long.MAX_VALUE, Direction.ASC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L, 8L);
        assertThat(repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId, connectorId, 0L, Long.MAX_VALUE, Direction.DESC, 2))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(14L, 8L);
        assertThat(repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId, connectorId, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(2L, 8L, 14L);

        // the bounds exclude the messages outside them, whose partitions' counts aren't trusted
        assertThat(repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId, connectorId, 3L, 13L, Direction.ASC, 10))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(8L);
        assertThat(repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId, connectorId, 3L, Long.MAX_VALUE, Direction.ASC, 1))
                .extracting(ClprMessage::getMessageId)
                .containsExactly(8L);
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
        assertThat(repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10))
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
        final var asc = repository.findByChannelIdAndMessageIdBetween(channelId, 2L, Long.MAX_VALUE, Direction.ASC, 10);
        final var desc =
                repository.findByChannelIdAndMessageIdBetween(channelId, 2L, Long.MAX_VALUE, Direction.DESC, 10);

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
        final var actual = repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                channelId, connectorId, 2L, Long.MAX_VALUE, Direction.ASC, 10);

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
        final var actual = repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                channelId, connectorId, 0L, Long.MAX_VALUE, Direction.ASC, 10);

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
        final var actual =
                repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10);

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
        final var actual =
                repository.findByChannelIdAndMessageIdBetween(channelId, 0L, Long.MAX_VALUE, Direction.ASC, 10);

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

    /** Message ids from first to last, owned by the other connector except for the one owned by the connector. */
    private static Map<Long, byte[]> owners(
            long first, long last, byte[] connectorId, long connectorMessageId, byte[] other) {
        final var owners = new TreeMap<Long, byte[]>();
        for (long id = first; id <= last; id++) {
            owners.put(id, id == connectorMessageId ? connectorId : other);
        }
        return owners;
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

    /**
     * Persists a partition's messages, owned by the connector of the message id, and the lookup rows the importer
     * would keep, one for the channel and one for each connector. A message's timestamp is the start plus its id.
     */
    private void persistPartition(byte[] channelId, long timestampStart, Map<Long, byte[]> connectorIds) {
        final var perConnector = new HashMap<ByteBuffer, List<Long>>();
        final var ids = connectorIds.keySet().stream().sorted().toList();
        for (final long id : ids) {
            final var connectorId = Objects.requireNonNull(connectorIds.get(id));
            domainBuilder
                    .clprMessage()
                    .customize(m -> m.channelId(channelId)
                            .connectorId(connectorId.length == 0 ? null : connectorId)
                            .consensusTimestamp(timestampStart + id)
                            .controlMessage(null)
                            .messageId(id)
                            .messageType(PayloadCase.MESSAGE.getNumber()))
                    .persist();
            if (connectorId.length != 0) {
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
}

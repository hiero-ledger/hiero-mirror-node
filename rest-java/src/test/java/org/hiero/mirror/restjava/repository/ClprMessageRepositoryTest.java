// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

@RequiredArgsConstructor
final class ClprMessageRepositoryTest extends RestJavaIntegrationTest {

    private final ClprMessageRepository repository;

    @Test
    void findByChannelIdAndTimestampBetween() {
        // given
        final var channelId = persistChannel(0L);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        final var inRange = persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE.getNumber());
        persist(domainBuilder.bytes(32), 200L, 1L, PayloadCase.MESSAGE.getNumber()); // another channel

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(
                channelId, 150L, 250L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).extracting(ClprMessageDto::messageId).containsExactly(inRange.getMessageId());
    }

    @Test
    void findByChannelIdAndTimestampBetweenInclusiveBounds() {
        // given
        final var channelId = persistChannel(0L);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(
                channelId, 100L, 200L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).extracting(ClprMessageDto::messageId).containsExactly(1L, 2L);
    }

    @Test
    void findByChannelIdAndTimestampBetweenOrderAndLimit() {
        // given
        final var channelId = persistChannel(0L);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE.getNumber());

        // when / then
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.DESC, 2))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(3L, 2L);
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 2))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(1L, 2L);
    }

    @Test
    void findByChannelIdAndTimestampBetweenOrdersByMessageIdWithinTimestampAndFiltersIt() {
        // given: messages of one bundle share a timestamp
        final var channelId = persistChannel(0L);
        persist(channelId, 200L, 3L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());

        // when / then
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(1L, 2L, 3L);
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.DESC, 10))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(3L, 2L, 1L);
        assertThat(repository.findByChannelIdAndTimestampBetween(channelId, 200L, 200L, 0L, 2L, Direction.DESC, 1))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(2L);
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 200L, 200L, 2L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessageDto::messageId)
                .containsExactly(2L, 3L);
    }

    @Test
    void findByChannelIdAndMessageIdBetween() {
        // given
        final var channelId = persistChannel(0L);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber(), null);
        final var second = persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber(), null);
        final var third = persist(channelId, 4_000_000_000_000_000L, 3L, PayloadCase.MESSAGE.getNumber(), null);
        persist(persistChannel(0L), 300L, 2L, PayloadCase.MESSAGE.getNumber(), null); // another channel

        // when
        final var asc = repository.findByChannelIdAndMessageIdBetween(channelId, 2L, Long.MAX_VALUE, Direction.ASC, 10);
        final var desc =
                repository.findByChannelIdAndMessageIdBetween(channelId, 2L, Long.MAX_VALUE, Direction.DESC, 10);

        // then: there's no timestamp range
        assertThat(asc)
                .extracting(ClprMessageDto::messageId)
                .containsExactly(second.getMessageId(), third.getMessageId());
        assertThat(desc)
                .extracting(ClprMessageDto::messageId)
                .containsExactly(third.getMessageId(), second.getMessageId());
    }

    @Test
    void findByChannelIdAndConnectorIdAndMessageIdBetween() {
        // given
        final var channelId = persistChannel(0L);
        final var connectorId = domainBuilder.bytes(32);
        final var match = persist(channelId, 4_000_000_000_000_000L, 2L, PayloadCase.MESSAGE.getNumber(), connectorId);
        persist(channelId, 300L, 1L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector
        persist(channelId, 400L, 3L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector

        // when
        final var actual = repository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                channelId, connectorId, 2L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).extracting(ClprMessageDto::messageId).containsExactly(match.getMessageId());
    }

    @Test
    void findByChannelIdAndConnectorIdAndTimestampBetween() {
        // given
        final var channelId = persistChannel(0L);
        final var connectorId = domainBuilder.bytes(32);
        final var match = persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber(), connectorId);
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber(), domainBuilder.bytes(32)); // another connector
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE_REPLY.getNumber(), null); // no connector

        // when
        final var actual = repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                channelId, connectorId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).extracting(ClprMessageDto::messageId).containsExactly(match.getMessageId());
    }

    @Test
    void findByChannelIdAndConnectorIdStartsAtTheLaterOfChannelAndConnector() {
        // given: the channel was created at 1 and the connector at 500
        final var channelId = persistChannel(0L);
        final var connectorId = domainBuilder.bytes(32);
        persistConnector(channelId, connectorId, 500L);
        domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(connectorId)
                        .consensusTimestamp(600L)
                        .controlMessage(null)
                        .messageId(1L)
                        .messageType(PayloadCase.MESSAGE.getNumber()))
                .persist();

        // when / then
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId, connectorId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessageDto::startTimestamp)
                .containsExactly(500L);
        assertThat(repository.findByChannelIdAndTimestampBetween(
                        channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .extracting(ClprMessageDto::startTimestamp)
                .containsExactly(1L);
    }

    @Test
    void findStartTimestamp() {
        // given: a channel created at 1, and a connector created at 500 that has no messages
        final var channelId = persistChannel(0L);
        final var connectorId = domainBuilder.bytes(32);
        persistConnector(channelId, connectorId, 500L);

        // when / then
        assertThat(repository.findStartTimestamp(channelId, null)).contains(1L);
        assertThat(repository.findStartTimestamp(channelId, connectorId)).contains(500L);
        assertThat(repository.findStartTimestamp(channelId, domainBuilder.bytes(32)))
                .isEmpty();
        assertThat(repository.findStartTimestamp(domainBuilder.bytes(32), null)).isEmpty();
    }

    @Test
    void findByChannelIdReturnsResponseAndControlMessagesWithoutConnector() {
        // given
        final var channelId = persistChannel(0L);
        final var response = domainBuilder
                .clprResponseMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(100L).messageId(1L))
                .persist();
        final var control = domainBuilder
                .clprControlMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(200L).messageId(2L))
                .persist();

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(
                channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual)
                .satisfiesExactly(
                        dto -> {
                            assertThat(dto.messageId()).isEqualTo(response.getMessageId());
                            assertThat(dto.messageType()).isEqualTo(PayloadCase.MESSAGE_REPLY.getNumber());
                            assertThat(dto.connectorId()).isNull();
                            assertThat(dto.replyStatus()).isEqualTo(response.getReplyStatus());
                            assertThat(dto.replyToMessageId()).isEqualTo(response.getReplyToMessageId());
                        },
                        dto -> {
                            assertThat(dto.messageId()).isEqualTo(control.getMessageId());
                            assertThat(dto.messageType()).isEqualTo(PayloadCase.CONTROL.getNumber());
                            assertThat(dto.connectorId()).isNull();
                            assertThat(dto.messageData()).isNull();
                        });
    }

    @Test
    void mapsColumns() {
        // given
        final var channelId = persistChannel(0L);
        final var message = domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .consensusTimestamp(100L)
                        .controlMessage(null)
                        .messageId(7L)
                        .messageType(PayloadCase.MESSAGE_REPLY.getNumber())
                        .replyStatus(ClprMessageReplyStatus.APPLICATION_ERROR_VALUE)
                        .replyToMessageId(4L))
                .persist();

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(
                channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).singleElement().satisfies(dto -> {
            assertThat(dto.acknowledged()).isFalse();
            assertThat(dto.channelId()).isEqualTo(channelId);
            assertThat(dto.connectorId()).isEqualTo(message.getConnectorId());
            assertThat(dto.consensusTimestamp()).isEqualTo(100L);
            assertThat(dto.messageData()).isEqualTo(message.getMessageData());
            assertThat(dto.messageId()).isEqualTo(7L);
            assertThat(dto.messageType()).isEqualTo(PayloadCase.MESSAGE_REPLY.getNumber());
            assertThat(dto.replyStatus()).isEqualTo(ClprMessageReplyStatus.APPLICATION_ERROR_VALUE);
            assertThat(dto.replyToMessageId()).isEqualTo(4L);
            assertThat(dto.runningHash()).isEqualTo(message.getRunningHash());
            assertThat(dto.sender()).isEqualTo(message.getSender());
            assertThat(dto.targetApplication()).isEqualTo(message.getTargetApplication());
        });
    }

    @Test
    void acknowledgedFromChannelAckedMessageId() {
        // given
        final var channelId = persistChannel(2L);
        persist(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 300L, 3L, PayloadCase.MESSAGE.getNumber());

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(
                channelId, 0L, 1000L, 0L, Long.MAX_VALUE, Direction.ASC, 10);

        // then
        assertThat(actual).extracting(ClprMessageDto::acknowledged).containsExactly(true, true, false);
    }

    /** Persists the channel that every message belongs to, and returns its id. */
    private byte[] persistChannel(long ackedMessageId) {
        final var channelId = domainBuilder.bytes(32);
        domainBuilder
                .clprChannel()
                .customize(c -> c.ackedMessageId(ackedMessageId)
                        .channelId(channelId)
                        .createdTimestamp(1L)
                        .nextMessageId(ackedMessageId + 2)
                        .status(ClprChannelStatus.ACTIVE_VALUE)
                        .timestampRange(Range.atLeast(1L)))
                .persist();
        return channelId;
    }

    private ClprMessage persist(byte[] channelId, long timestamp, long messageId, int type) {
        return persist(channelId, timestamp, messageId, type, domainBuilder.bytes(32));
    }

    private ClprMessage persist(
            byte[] channelId, long timestamp, long messageId, int type, byte @Nullable [] connectorId) {
        persistConnector(channelId, connectorId, 1L);
        return domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(connectorId)
                        .consensusTimestamp(timestamp)
                        .controlMessage(null)
                        .messageId(messageId)
                        .messageType(type))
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

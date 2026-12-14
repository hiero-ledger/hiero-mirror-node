// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

@RequiredArgsConstructor
final class ClprMessageRepositoryTest extends RestJavaIntegrationTest {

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
        // given: messages of one bundle share a timestamp
        final var channelId = domainBuilder.bytes(32);
        persist(channelId, 200L, 3L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 1L, PayloadCase.MESSAGE.getNumber());
        persist(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());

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
    void findByChannelIdAndConnectorIdAndMessageIdBetween() {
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
        final var response = domainBuilder
                .clprResponseMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(100L).messageId(1L))
                .persist();
        final var control = domainBuilder
                .clprControlMessage()
                .customize(m -> m.channelId(channelId).consensusTimestamp(200L).messageId(2L))
                .persist();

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

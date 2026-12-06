// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class ClprMessageMapperTest {

    private ClprMessageMapper mapper;

    @BeforeEach
    void setup() {
        mapper = new ClprMessageMapperImpl(new BytesMapperImpl(), new CommonMapperImpl());
    }

    @Test
    void mapData() {
        // given
        final var message = ClprMessageDto.builder()
                .acknowledged(true)
                .channelId(new byte[] {0x01, 0x02})
                .connectorId(new byte[] {0x03})
                .consensusTimestamp(1_000_000_001L)
                .messageData(new byte[] {(byte) 0xde, (byte) 0xad})
                .messageId(5L)
                .messageType(PayloadCase.MESSAGE.getNumber())
                .runningHash(new byte[] {(byte) 0xaa})
                .sender(new byte[] {0x04})
                .targetApplication(new byte[] {0x05})
                .build();

        // when
        final var actual = mapper.map(message);

        // then
        assertThat(actual.getAcknowledged()).isTrue();
        assertThat(actual.getChannelId()).isEqualTo("0x0102");
        assertThat(actual.getConnectorId()).isEqualTo("0x03");
        assertThat(actual.getMessageData()).isEqualTo("0xdead");
        assertThat(actual.getMessageId()).isEqualTo(5L);
        assertThat(actual.getReplyStatus()).isNull();
        assertThat(actual.getReplyToMessageId()).isNull();
        assertThat(actual.getRunningHash()).isEqualTo("0xaa");
        assertThat(actual.getSender()).isEqualTo("0x04");
        assertThat(actual.getTargetApplication()).isEqualTo("0x05");
        assertThat(actual.getTimestamp()).isEqualTo("1.000000001");
        assertThat(actual.getType().getValue()).isEqualTo("DATA");
    }

    @Test
    void mapResponse() {
        // given
        final var message = ClprMessageDto.builder()
                .channelId(new byte[] {0x01})
                .consensusTimestamp(2_000_000_000L)
                .messageId(6L)
                .messageType(PayloadCase.MESSAGE_REPLY.getNumber())
                .replyStatus(ClprMessageReplyStatus.SUCCESS_VALUE)
                .replyToMessageId(5L)
                .build();

        // when
        final var actual = mapper.map(message);

        // then
        assertThat(actual.getAcknowledged()).isFalse();
        assertThat(actual.getConnectorId()).isNull();
        assertThat(actual.getReplyStatus().getValue()).isEqualTo("SUCCESS");
        assertThat(actual.getReplyToMessageId()).isEqualTo(5L);
        assertThat(actual.getSender()).isNull();
        assertThat(actual.getTargetApplication()).isNull();
        assertThat(actual.getType().getValue()).isEqualTo("RESPONSE");
    }

    @Test
    void mapUnknownTypeAndReplyStatus() {
        // given: numbers this version doesn't know must not fail the whole response
        final var message = ClprMessageDto.builder()
                .channelId(new byte[] {0x01})
                .messageType(99)
                .replyStatus(99)
                .build();

        // when
        final var actual = mapper.map(message);

        // then
        assertThat(actual.getType().getValue()).isEqualTo("UNKNOWN");
        assertThat(actual.getReplyStatus().getValue()).isEqualTo("UNKNOWN");
    }

    @ParameterizedTest
    @EnumSource(
            value = ClprMessageReplyStatus.class,
            names = {"UNRECOGNIZED"},
            mode = EnumSource.Mode.EXCLUDE)
    void mapEveryReplyStatus(ClprMessageReplyStatus status) {
        // given
        final var message = ClprMessageDto.builder()
                .channelId(new byte[] {0x01})
                .messageType(PayloadCase.MESSAGE_REPLY.getNumber())
                .replyStatus(status.getNumber())
                .build();

        // when / then
        assertThat(mapper.map(message).getReplyStatus().getValue()).isEqualTo(status.name());
    }

    @Test
    void mapControl() {
        // given
        final var message = ClprMessageDto.builder()
                .channelId(new byte[] {0x01})
                .messageType(PayloadCase.CONTROL.getNumber())
                .build();

        // when
        final var actual = mapper.map(message);

        // then
        assertThat(actual.getType().getValue()).isEqualTo("CONTROL");
        assertThat(actual.getConnectorId()).isNull();
        assertThat(actual.getMessageData()).isNull();
        assertThat(actual.getReplyStatus()).isNull();
        assertThat(actual.getSender()).isNull();
    }
}

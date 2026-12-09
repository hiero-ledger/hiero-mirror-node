// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE_VALUE;
import static com.hederahashgraph.api.proto.java.ClprChannelStatus.CLOSED_VALUE;
import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PAUSED_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.parameter.ClprId;
import org.hiero.mirror.restjava.parameter.NumberRangeParameter;
import org.hiero.mirror.restjava.parameter.TimestampParameter;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

final class ClprServiceTest {

    private static final byte[] CHANNEL_ID = new byte[] {1, 2, 3};
    private static final byte[] CONNECTOR_ID = new byte[] {4, 5, 6};
    private static final String CREATED_TIMESTAMP = "createdTimestamp";

    private ClprChannelRepository channelRepository;
    private ClprMessageRepository messageRepository;
    private ClprService service;

    @BeforeEach
    void setup() {
        channelRepository = mock(ClprChannelRepository.class);
        messageRepository = mock(ClprMessageRepository.class);
        service = new ClprServiceImpl(channelRepository, messageRepository);
    }

    @Test
    void getChannelsById() {
        // given: without a timestamp the bounds are open, so this is the current state
        when(channelRepository.findByChannelIdAndTimestampBetween(CHANNEL_ID, 0L, Long.MAX_VALUE, null))
                .thenReturn(List.of(channel(ACTIVE_VALUE)));
        final var request =
                ClprChannelsRequest.builder().channelId(new ClprId(CHANNEL_ID)).build();

        // when / then
        assertThat(service.getChannels(request)).singleElement().satisfies(c -> {
            assertThat(c.getChannelId()).isEqualTo(CHANNEL_ID);
            assertThat(c.getStatus()).isEqualTo(ACTIVE_VALUE);
        });
    }

    @Test
    void getChannelsByIdWithStatus() {
        // given
        final var request = ClprChannelsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .status(ClprChannelStatus.ACTIVE)
                .build();

        // when
        service.getChannels(request);

        // then
        verify(channelRepository).findByChannelIdAndTimestampBetween(CHANNEL_ID, 0L, Long.MAX_VALUE, ACTIVE_VALUE);
    }

    @Test
    void getChannelsByIdAsOfTimestamp() {
        // given: eq becomes lte, so the as-of range is (0, 150]
        when(channelRepository.findByChannelIdAndTimestampBetween(CHANNEL_ID, 0L, 150L, null))
                .thenReturn(List.of(channel(PAUSED_VALUE)));
        final var request = ClprChannelsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .timestamp(timestamp(param(RangeOperator.EQ, 150L)))
                .build();

        // when / then
        assertThat(service.getChannels(request))
                .singleElement()
                .satisfies(c -> assertThat(c.getStatus()).isEqualTo(PAUSED_VALUE));
    }

    @Test
    void getChannelsByIdAsOfTimestampWithStatus() {
        // given
        final var request = ClprChannelsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .status(ClprChannelStatus.PAUSED)
                .timestamp(timestamp(param(RangeOperator.LTE, 150L)))
                .build();

        // when
        service.getChannels(request);

        // then
        verify(channelRepository).findByChannelIdAndTimestampBetween(CHANNEL_ID, 0L, 150L, PAUSED_VALUE);
    }

    @Test
    void getChannelsList() {
        // given
        final var items = List.of(
                item(CHANNEL_ID, 3_000L, ACTIVE_VALUE),
                item(new byte[] {8, 8}, 2_000L, PAUSED_VALUE),
                item(new byte[] {9, 9}, 1_000L, CLOSED_VALUE));
        when(channelRepository.findAllByCreatedTimestampBetween(0L, Long.MAX_VALUE, null, Direction.DESC, 25))
                .thenReturn(items);

        // when / then
        assertThat(service.getChannels(ClprChannelsRequest.builder().build()))
                .extracting(ClprChannel::getStatus)
                .containsExactly(ACTIVE_VALUE, PAUSED_VALUE, CLOSED_VALUE);
    }

    @Test
    void getChannelsListWithBoundsStatusOrderAndLimit() {
        // given: gt/lt are converted to inclusive bounds
        final var request = ClprChannelsRequest.builder()
                .limit(10)
                .order(Direction.ASC)
                .status(ClprChannelStatus.CLOSED)
                .timestamp(timestamp(param(RangeOperator.GT, 100L), param(RangeOperator.LT, 200L)))
                .build();

        // when
        service.getChannels(request);

        // then
        verify(channelRepository).findAllByCreatedTimestampBetween(101L, 199L, CLOSED_VALUE, Direction.ASC, 10);
    }

    @Test
    void getChannelsRejectsInvalidRange() {
        // given
        final var request = ClprChannelsRequest.builder()
                .timestamp(timestamp(param(RangeOperator.GTE, 200L), param(RangeOperator.LTE, 100L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getChannels(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getChannelsRejectsNotEqualsOperator() {
        // given
        final var request = ClprChannelsRequest.builder()
                .timestamp(timestamp(param(RangeOperator.NE, 100L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getChannels(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getChannelsRejectsRepeatedOperator() {
        // given
        final var request = ClprChannelsRequest.builder()
                .timestamp(timestamp(param(RangeOperator.GT, 100L), param(RangeOperator.GTE, 200L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getChannels(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getMessages() {
        // given
        when(messageRepository.findByChannelIdAndMessageIdBetween(CHANNEL_ID, 0L, Long.MAX_VALUE, Direction.DESC, 25))
                .thenReturn(List.of(message(150L, PayloadCase.MESSAGE.getNumber())));
        final var request =
                ClprMessagesRequest.builder().channelId(new ClprId(CHANNEL_ID)).build();

        // when / then
        assertThat(service.getMessages(request)).singleElement().satisfies(m -> {
            assertThat(m.channelId()).isEqualTo(CHANNEL_ID);
            assertThat(m.consensusTimestamp()).isEqualTo(150L);
            assertThat(m.messageType()).isEqualTo(PayloadCase.MESSAGE.getNumber());
        });
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getMessagesWithMessageIdBounds() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(
                        new NumberRangeParameter(RangeOperator.GT, 5L),
                        new NumberRangeParameter(RangeOperator.LTE, 9L)))
                .build();

        // when
        service.getMessages(request);

        // then
        verify(messageRepository).findByChannelIdAndMessageIdBetween(CHANNEL_ID, 6L, 9L, Direction.DESC, 25);
    }

    @Test
    void getMessagesWithExclusiveUpperBound() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(
                        new NumberRangeParameter(RangeOperator.GTE, 3L),
                        new NumberRangeParameter(RangeOperator.LT, 10L)))
                .order(Direction.ASC)
                .build();

        // when
        service.getMessages(request);

        // then
        verify(messageRepository).findByChannelIdAndMessageIdBetween(CHANNEL_ID, 3L, 9L, Direction.ASC, 25);
    }

    @Test
    void getMessagesMessageIdEqual() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(new NumberRangeParameter(RangeOperator.EQ, 5L)))
                .build();

        // when
        service.getMessages(request);

        // then: the range is just that id
        verify(messageRepository).findByChannelIdAndMessageIdBetween(CHANNEL_ID, 5L, 5L, Direction.DESC, 25);
    }

    @Test
    void getMessagesByConnector() {
        // given
        when(messageRepository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        CHANNEL_ID, CONNECTOR_ID, 0L, Long.MAX_VALUE, Direction.ASC, 10))
                .thenReturn(List.of(message(150L, PayloadCase.MESSAGE.getNumber())));
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .connectorId(new ClprId(CONNECTOR_ID))
                .limit(10)
                .order(Direction.ASC)
                .build();

        // when / then
        assertThat(service.getMessages(request)).hasSize(1);
        verify(messageRepository, never())
                .findByChannelIdAndMessageIdBetween(any(), anyLong(), anyLong(), any(), anyInt());
    }

    @Test
    void getMessagesRejectsNotEqualMessageId() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(new NumberRangeParameter(RangeOperator.NE, 5L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void getMessagesRejectsEqualMessageIdWithRange() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(
                        new NumberRangeParameter(RangeOperator.EQ, 5L), new NumberRangeParameter(RangeOperator.GT, 1L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void getMessagesRejectsInvalidMessageIdRange() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(
                        new NumberRangeParameter(RangeOperator.GTE, 10L),
                        new NumberRangeParameter(RangeOperator.LT, 5L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void getMessagesRejectsRepeatedMessageIdOperator() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .messageId(messageId(
                        new NumberRangeParameter(RangeOperator.GT, 1L),
                        new NumberRangeParameter(RangeOperator.GTE, 2L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    private static ClprMessageDto message(long consensusTimestamp, int type) {
        return ClprMessageDto.builder()
                .channelId(CHANNEL_ID)
                .consensusTimestamp(consensusTimestamp)
                .messageId(1L)
                .messageType(type)
                .build();
    }

    private static ClprChannel channel(int status) {
        return item(CHANNEL_ID, 0L, status);
    }

    private static TimestampParameter param(RangeOperator operator, long value) {
        return new TimestampParameter(operator, value);
    }

    private static Bound timestamp(TimestampParameter... params) {
        return Bound.of(params, "timestamp", null);
    }

    private static Bound messageId(NumberRangeParameter... params) {
        return new Bound(params, false, "message.id", null);
    }

    private static ClprChannel item(byte[] channelId, long created, int status) {
        return ClprChannel.builder()
                .channelId(channelId)
                .createdTimestamp(created)
                .status(status)
                .build();
    }
}

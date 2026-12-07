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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.rest.model.ClprMessageType;
import org.hiero.mirror.restjava.RestJavaProperties;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.parameter.NumberRangeParameter;
import org.hiero.mirror.restjava.parameter.TimestampParameter;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort.Direction;

final class ClprServiceTest {

    private static final byte[] CHANNEL_ID = new byte[] {1, 2, 3};
    private static final byte[] CONNECTOR_ID = new byte[] {4, 5, 6};
    private static final String CREATED_TIMESTAMP = "createdTimestamp";
    private static final long LOWER = 100L;

    private ClprChannelRepository channelRepository;
    private ClprMessageRepository messageRepository;
    private final RestJavaProperties properties = new RestJavaProperties();
    private ClprService service;

    @BeforeEach
    void setup() {
        channelRepository = mock(ClprChannelRepository.class);
        messageRepository = mock(ClprMessageRepository.class);
        service = new ClprServiceImpl(channelRepository, messageRepository, properties);
    }

    @Test
    void getChannelsById() {
        // given: without a timestamp the bounds are open, so this is the current state
        when(channelRepository.findByChannelIdAndTimestampBetween(CHANNEL_ID, 0L, Long.MAX_VALUE, null))
                .thenReturn(List.of(channel(ACTIVE_VALUE)));
        final var request = ClprChannelsRequest.builder().channelId(CHANNEL_ID).build();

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
                .channelId(CHANNEL_ID)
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
                .channelId(CHANNEL_ID)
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
                .channelId(CHANNEL_ID)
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
        when(messageRepository.findByChannelIdAndTimestampBetween(
                        CHANNEL_ID, 100L, 200L, 0L, Long.MAX_VALUE, null, Direction.DESC, 25))
                .thenReturn(List.of(message(150L, PayloadCase.MESSAGE.getNumber())));
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .build();

        // when / then
        assertThat(service.getMessages(request).messages()).singleElement().satisfies(m -> {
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
                .channelId(CHANNEL_ID)
                .messageId(new Bound(
                        new NumberRangeParameter[] {
                            new NumberRangeParameter(RangeOperator.GT, 5L),
                            new NumberRangeParameter(RangeOperator.LTE, 9L)
                        },
                        false,
                        "message.id",
                        null))
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .build();

        // when
        service.getMessages(request);

        // then
        verify(messageRepository)
                .findByChannelIdAndTimestampBetween(CHANNEL_ID, 100L, 200L, 6L, 9L, null, Direction.DESC, 25);
    }

    @ParameterizedTest
    @CsvSource({"DATA,1", "RESPONSE,2", "CONTROL,3"})
    void getMessagesFiltersByTypeNumber(ClprMessageType type, int ignored) {
        // given
        final int number = switch (type) {
            case DATA -> PayloadCase.MESSAGE.getNumber();
            case RESPONSE -> PayloadCase.MESSAGE_REPLY.getNumber();
            case CONTROL -> PayloadCase.CONTROL.getNumber();
            case UNKNOWN -> throw new IllegalArgumentException();
        };
        when(messageRepository.findByChannelIdAndTimestampBetween(
                        CHANNEL_ID, 100L, 200L, 0L, Long.MAX_VALUE, number, Direction.DESC, 25))
                .thenReturn(List.of(message(150L, number)));
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .type(type)
                .build();

        // when / then
        assertThat(service.getMessages(request).messages())
                .singleElement()
                .satisfies(m -> assertThat(m.messageType()).isEqualTo(number));
    }

    @ParameterizedTest
    @EnumSource(
            value = RangeOperator.class,
            names = {"EQ", "NE"})
    void getMessagesRejectsUnsupportedMessageIdOperator(RangeOperator operator) {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .messageId(new Bound(
                        new NumberRangeParameter[] {new NumberRangeParameter(operator, 5L)}, false, "message.id", null))
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void getMessagesByConnectorAndType() {
        // given
        when(messageRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        CHANNEL_ID,
                        CONNECTOR_ID,
                        100L,
                        200L,
                        0L,
                        Long.MAX_VALUE,
                        PayloadCase.MESSAGE.getNumber(),
                        Direction.ASC,
                        10))
                .thenReturn(List.of(message(150L, PayloadCase.MESSAGE.getNumber())));
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ID)
                .limit(10)
                .order(Direction.ASC)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .type(ClprMessageType.DATA)
                .build();

        // when / then
        assertThat(service.getMessages(request).messages()).hasSize(1);
        verify(messageRepository)
                .findByChannelIdAndConnectorIdAndTimestampBetween(
                        CHANNEL_ID,
                        CONNECTOR_ID,
                        100L,
                        200L,
                        0L,
                        Long.MAX_VALUE,
                        PayloadCase.MESSAGE.getNumber(),
                        Direction.ASC,
                        10);
    }

    @Test
    void getMessagesWithExclusiveBounds() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GT, 100L), param(RangeOperator.LT, 200L)))
                .build();

        // when
        service.getMessages(request);

        // then
        verify(messageRepository)
                .findByChannelIdAndTimestampBetween(
                        CHANNEL_ID, 101L, 199L, 0L, Long.MAX_VALUE, null, Direction.DESC, 25);
    }

    @Test
    void getMessagesDefaultDescendingReturnsLatestMaximumRangeAndResumesBeforeIt() {
        // given
        final long max = properties.getMaxClprMessagesTimestampRange().toNanos();
        final long before = DomainUtils.now();
        when(messageRepository.findByChannelIdAndTimestampBetween(
                        eq(CHANNEL_ID), anyLong(), anyLong(), eq(0L), eq(Long.MAX_VALUE), isNull(), any(), anyInt()))
                .thenReturn(List.of(messageOfChannelCreatedAt(1L)));

        // when
        final var result = service.getMessages(
                ClprMessagesRequest.builder().channelId(CHANNEL_ID).build());

        // then
        final long after = DomainUtils.now();
        final var bounds = captureMessageBounds();
        assertThat(bounds.upper()).isBetween(before, after);
        assertThat(bounds.upper() - bounds.lower()).isEqualTo(max);
        assertThat(result.resumeTimestamp()).isEqualTo(bounds.lower());
    }

    @Test
    void getMessagesDefaultDescendingStopsResumingOnceWindowReachesChannelCreation() {
        // given: the channel was created inside the window, so nothing is older
        final long created = DomainUtils.now() - 1_000_000_000L;
        when(messageRepository.findByChannelIdAndTimestampBetween(
                        eq(CHANNEL_ID), anyLong(), anyLong(), eq(0L), eq(Long.MAX_VALUE), isNull(), any(), anyInt()))
                .thenReturn(List.of(messageOfChannelCreatedAt(created)));

        // when
        final var result = service.getMessages(
                ClprMessagesRequest.builder().channelId(CHANNEL_ID).build());

        // then
        assertThat(result.resumeTimestamp()).isNull();
    }

    @Test
    void getMessagesDefaultDescendingEmptyWindowOfUnknownChannelHasNoResume() {
        // when
        final var result = service.getMessages(
                ClprMessagesRequest.builder().channelId(CHANNEL_ID).build());

        // then
        assertThat(result.messages()).isEmpty();
        assertThat(result.resumeTimestamp()).isNull();
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getMessagesAscendingWithoutLowerBoundStartsAtHistoryAndResumesForward() {
        // given
        final long max = properties.getMaxClprMessagesTimestampRange().toNanos();
        when(messageRepository.findStartTimestamp(CHANNEL_ID, null)).thenReturn(Optional.of(1_000L));

        // when
        final var result = service.getMessages(ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .order(Direction.ASC)
                .build());

        // then: the window is the first one, and the next link crawls on up to now
        final var bounds = captureMessageBounds();
        assertThat(bounds.lower()).isEqualTo(1_000L);
        assertThat(bounds.upper()).isEqualTo(1_000L + max);
        assertThat(result.resumeTimestamp()).isEqualTo(1_000L + max);
    }

    @Test
    void getMessagesAscendingWithUpperOnlyLinksOnToNewerMessages() {
        // given: timestamp=lt:X&order=asc must not drop what's before X - 30d
        final long max = properties.getMaxClprMessagesTimestampRange().toNanos();
        when(messageRepository.findStartTimestamp(CHANNEL_ID, null)).thenReturn(Optional.of(1_000L));

        // when
        final var result = service.getMessages(ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .order(Direction.ASC)
                .timestamp(timestamp(param(RangeOperator.LT, 3 * max)))
                .build());

        // then
        final var bounds = captureMessageBounds();
        assertThat(bounds.lower()).isEqualTo(1_000L);
        assertThat(bounds.upper()).isEqualTo(1_000L + max);
        assertThat(result.resumeTimestamp()).isEqualTo(1_000L + max);
    }

    @Test
    void getMessagesAscendingWithoutLowerBoundStartsAtConnectorCreation() {
        // given: the connector was created long after the channel
        when(messageRepository.findStartTimestamp(CHANNEL_ID, CONNECTOR_ID)).thenReturn(Optional.of(50_000L));

        // when
        service.getMessages(ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ID)
                .order(Direction.ASC)
                .build());

        // then
        verifyMessagesQuery(
                50_000L, 50_000L + properties.getMaxClprMessagesTimestampRange().toNanos(), true);
    }

    @Test
    void getMessagesAscendingWithoutLowerBoundForUnknownChannelIsEmpty() {
        // when
        final var result = service.getMessages(ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .order(Direction.ASC)
                .build());

        // then
        assertThat(result.messages()).isEmpty();
        assertThat(result.resumeTimestamp()).isNull();
        verify(messageRepository, never())
                .findByChannelIdAndTimestampBetween(
                        any(), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), anyInt());
    }

    @Test
    void getMessagesDescendingEmptyWindowResumesBackToHistoryStart() {
        // given: a quiet period longer than the window, with nothing returned
        when(messageRepository.findStartTimestamp(CHANNEL_ID, null)).thenReturn(Optional.of(1L));

        // when
        final var result = service.getMessages(
                ClprMessagesRequest.builder().channelId(CHANNEL_ID).build());

        // then
        assertThat(result.messages()).isEmpty();
        assertThat(result.resumeTimestamp()).isEqualTo(captureMessageBounds().lower());
    }

    @Test
    void getMessagesDescendingEmptyWindowStopsAtConnectorCreation() {
        // given: the connector was created inside the window
        when(messageRepository.findStartTimestamp(CHANNEL_ID, CONNECTOR_ID))
                .thenReturn(Optional.of(DomainUtils.now() - 1_000_000_000L));

        // when
        final var result = service.getMessages(ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ID)
                .build());

        // then
        assertThat(result.resumeTimestamp()).isNull();
    }

    @ParameterizedTest
    @EnumSource(Direction.class)
    void getMessagesTruncatesLowerOnlyRange(Direction order) {
        // given
        final long max = properties.getMaxClprMessagesTimestampRange().toNanos();
        final long lower = 1_000L;
        final long now = DomainUtils.now();
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .order(order)
                .timestamp(timestamp(param(RangeOperator.GTE, lower)))
                .build();

        // when
        final var result = service.getMessages(request);

        // then: the upper bound is now, and the window is the oldest part when ascending, the newest when descending
        final var bounds = captureMessageBounds();
        if (order == Direction.ASC) {
            assertThat(bounds.lower()).isEqualTo(lower);
            assertThat(bounds.upper()).isEqualTo(lower + max);
            assertThat(result.resumeTimestamp()).isEqualTo(lower + max);
        } else {
            assertThat(bounds.upper()).isBetween(now, DomainUtils.now());
            assertThat(bounds.upper() - bounds.lower()).isEqualTo(max);
            assertThat(result.resumeTimestamp()).isEqualTo(bounds.lower());
        }
    }

    @Test
    void getMessagesRejectsUnknownType() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .type(ClprMessageType.UNKNOWN)
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(request)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getMessagesTruncatesOneSidedRanges() {
        // given
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final long upper = 3 * maxRange;
        when(messageRepository.findByChannelIdAndTimestampBetween(
                        eq(CHANNEL_ID), anyLong(), anyLong(), eq(0L), eq(Long.MAX_VALUE), isNull(), any(), anyInt()))
                .thenReturn(List.of(messageOfChannelCreatedAt(1L)));
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.LTE, upper)))
                .build();

        // when
        final var result = service.getMessages(request);

        // then
        assertThat(result.resumeTimestamp()).isEqualTo(upper - maxRange);
        verifyMessagesQuery(upper - maxRange, upper, false);
    }

    @Test
    void getMessagesTruncatesLowerOnlyRangeDescending() {
        // given: an open upper bound is now, so the range from the lower bound is wider than the maximum
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L)))
                .build();
        final long before = DomainUtils.now();

        // when
        final var result = service.getMessages(request);

        // then: the newest part is kept, and the link continues back from its lower edge
        final long after = DomainUtils.now();
        final var bounds = captureMessageBounds();
        assertThat(bounds.upper()).isBetween(before, after);
        assertThat(bounds.upper() - bounds.lower()).isEqualTo(maxRange);
        assertThat(result.resumeTimestamp()).isEqualTo(bounds.lower());
        verifyNoInteractions(channelRepository);
    }

    @Test
    void getMessagesTruncatesLowerOnlyRangeAscending() {
        // given
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .order(Direction.ASC)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L)))
                .build();

        // when
        final var result = service.getMessages(request);

        // then: the oldest part is kept, and the link continues forward from its upper edge
        assertThat(result.resumeTimestamp()).isEqualTo(100L + maxRange);
        verifyMessagesQuery(100L, 100L + maxRange, false);
        verify(messageRepository, never()).findStartTimestamp(any(), any());
    }

    @Test
    void getMessagesLowerOnlyRangeWithinMaximumHasNoResume() {
        // given
        final long lower = DomainUtils.now() - 1_000_000_000L;
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, lower)))
                .build();

        // when
        final var result = service.getMessages(request);

        // then
        assertThat(result.resumeTimestamp()).isNull();
        assertThat(captureMessageBounds().lower()).isEqualTo(lower);
    }

    @Test
    void getMessagesLowerBoundInTheFutureIsEmpty() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, DomainUtils.now() + 1_000_000_000_000L)))
                .build();

        // when / then
        assertThat(service.getMessages(request).messages()).isEmpty();
        verifyNoInteractions(messageRepository);
    }

    @Test
    void getMessagesExplicitTimestampHasNoResume() {
        // given
        final var request = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LTE, 200L)))
                .build();

        // when
        final var result = service.getMessages(request);

        // then
        assertThat(result.resumeTimestamp()).isNull();
        verifyNoInteractions(channelRepository);
    }

    @ParameterizedTest
    @MethodSource("boundedRanges")
    void getMessagesAcceptsRangeOfExactlyMaximum(
            RangeOperator lowerOperator, RangeOperator upperOperator, boolean withConnector) {
        // given
        final long lower = inclusiveLower(lowerOperator);
        final long upper = lower + properties.getMaxClprMessagesTimestampRange().toNanos();
        final var request = messagesRequest(lowerOperator, upperOperator, upper, withConnector);

        // when
        service.getMessages(request);

        // then
        verifyMessagesQuery(lower, upper, withConnector);
    }

    @ParameterizedTest
    @MethodSource("boundedRanges")
    void getMessagesTruncatesDescendingRangeOneNanosecondOverMaximum(
            RangeOperator lowerOperator, RangeOperator upperOperator, boolean withConnector) {
        // given
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final long upper = inclusiveLower(lowerOperator) + maxRange + 1;
        final var request = messagesRequest(lowerOperator, upperOperator, upper, withConnector);

        // when
        final var result = service.getMessages(request);

        // then the newest part is kept and the oldest nanosecond is left to the next link
        assertThat(result.resumeTimestamp()).isEqualTo(upper - maxRange);
        verifyMessagesQuery(upper - maxRange, upper, withConnector);
    }

    @ParameterizedTest
    @MethodSource("boundedRanges")
    void getMessagesTruncatesAscendingRangeOneNanosecondOverMaximum(
            RangeOperator lowerOperator, RangeOperator upperOperator, boolean withConnector) {
        // given
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final long lower = inclusiveLower(lowerOperator);
        final long upper = lower + maxRange + 1;
        final var request = messagesRequest(lowerOperator, upperOperator, upper, withConnector, Direction.ASC);

        // when
        final var result = service.getMessages(request);

        // then the oldest part is kept and the newest nanosecond is left to the next link
        assertThat(result.resumeTimestamp()).isEqualTo(lower + maxRange);
        verifyMessagesQuery(lower, lower + maxRange, withConnector);
    }

    @Test
    void getMessagesRejectsInvalidTimestamp() {
        // given
        final var notEqual = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.NE, 100L)))
                .build();
        final var inverted = ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .timestamp(timestamp(param(RangeOperator.GTE, 200L), param(RangeOperator.LTE, 100L)))
                .build();

        // when / then
        assertThatThrownBy(() -> service.getMessages(notEqual)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getMessages(inverted)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(messageRepository);
    }

    private static Stream<Arguments> boundedRanges() {
        final var lowerOperators = List.of(RangeOperator.GT, RangeOperator.GTE);
        final var upperOperators = List.of(RangeOperator.LT, RangeOperator.LTE);
        return lowerOperators.stream()
                .flatMap(lower -> upperOperators.stream()
                        .flatMap(upper ->
                                Stream.of(true, false).map(connector -> Arguments.of(lower, upper, connector))));
    }

    /** The inclusive lower bound the service computes for a lower operator and a raw value of {@code LOWER}. */
    private static long inclusiveLower(RangeOperator lowerOperator) {
        return lowerOperator == RangeOperator.GT ? LOWER + 1 : LOWER;
    }

    /** Builds a request whose adjusted inclusive upper bound is {@code upper}, whatever the upper operator. */
    private static ClprMessagesRequest messagesRequest(
            RangeOperator lowerOperator, RangeOperator upperOperator, long upper, boolean withConnector) {
        return messagesRequest(lowerOperator, upperOperator, upper, withConnector, Direction.DESC);
    }

    private static ClprMessagesRequest messagesRequest(
            RangeOperator lowerOperator,
            RangeOperator upperOperator,
            long upper,
            boolean withConnector,
            Direction order) {
        final long rawUpper = upperOperator == RangeOperator.LT ? upper + 1 : upper;
        return ClprMessagesRequest.builder()
                .channelId(CHANNEL_ID)
                .connectorId(withConnector ? CONNECTOR_ID : null)
                .order(order)
                .timestamp(timestamp(param(lowerOperator, LOWER), param(upperOperator, rawUpper)))
                .build();
    }

    private void verifyMessagesQuery(long lower, long upper, boolean withConnector) {
        if (withConnector) {
            verify(messageRepository)
                    .findByChannelIdAndConnectorIdAndTimestampBetween(
                            eq(CHANNEL_ID),
                            eq(CONNECTOR_ID),
                            eq(lower),
                            eq(upper),
                            eq(0L),
                            eq(Long.MAX_VALUE),
                            isNull(),
                            any(),
                            anyInt());
            return;
        }

        verify(messageRepository)
                .findByChannelIdAndTimestampBetween(
                        eq(CHANNEL_ID), eq(lower), eq(upper), eq(0L), eq(Long.MAX_VALUE), isNull(), any(), anyInt());
    }

    private static ClprMessageDto messageOfChannelCreatedAt(long channelCreatedTimestamp) {
        return ClprMessageDto.builder()
                .startTimestamp(channelCreatedTimestamp)
                .channelId(CHANNEL_ID)
                .consensusTimestamp(channelCreatedTimestamp)
                .messageId(1L)
                .messageType(PayloadCase.MESSAGE.getNumber())
                .build();
    }

    private static ClprMessageDto message(long consensusTimestamp, int type) {
        return ClprMessageDto.builder()
                .channelId(CHANNEL_ID)
                .consensusTimestamp(consensusTimestamp)
                .messageId(1L)
                .messageType(type)
                .build();
    }

    private MessageBounds captureMessageBounds() {
        final var lower = ArgumentCaptor.forClass(Long.class);
        final var upper = ArgumentCaptor.forClass(Long.class);
        verify(messageRepository)
                .findByChannelIdAndTimestampBetween(
                        eq(CHANNEL_ID),
                        lower.capture(),
                        upper.capture(),
                        eq(0L),
                        eq(Long.MAX_VALUE),
                        isNull(),
                        any(),
                        anyInt());
        return new MessageBounds(lower.getValue(), upper.getValue());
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

    private static ClprChannel item(byte[] channelId, long created, int status) {
        return ClprChannel.builder()
                .channelId(channelId)
                .createdTimestamp(created)
                .status(status)
                .build();
    }

    private record MessageBounds(long lower, long upper) {}
}

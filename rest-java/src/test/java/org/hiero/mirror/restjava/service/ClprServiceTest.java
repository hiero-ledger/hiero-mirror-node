// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE_VALUE;
import static com.hederahashgraph.api.proto.java.ClprChannelStatus.CLOSED_VALUE;
import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PAUSED_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprConnectorsRequest;
import org.hiero.mirror.restjava.parameter.ClprId;
import org.hiero.mirror.restjava.parameter.TimestampParameter;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprConnectorRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

final class ClprServiceTest {

    private static final byte[] CHANNEL_ID = new byte[] {1, 2, 3};
    private static final byte[] CONNECTOR_ID = new byte[] {4, 5};

    private ClprChannelRepository channelRepository;
    private ClprConnectorRepository connectorRepository;
    private ClprService service;

    @BeforeEach
    void setup() {
        channelRepository = mock(ClprChannelRepository.class);
        connectorRepository = mock(ClprConnectorRepository.class);
        service = new ClprServiceImpl(channelRepository, connectorRepository);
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
    void getChannelsByIdWithDeleted() {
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
    void getChannelsByIdAsOfTimestampWithDeleted() {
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
    void getConnectorsById() {
        // given: without a timestamp the bounds are open, so this is the current state
        when(connectorRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        CHANNEL_ID, CONNECTOR_ID, 0L, Long.MAX_VALUE, null))
                .thenReturn(List.of(connector(false)));
        final var request = ClprConnectorsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .connectorId(new ClprId(CONNECTOR_ID))
                .build();

        // when / then
        assertThat(service.getConnectors(request)).singleElement().satisfies(c -> {
            assertThat(c.getChannelId()).isEqualTo(CHANNEL_ID);
            assertThat(c.getConnectorId()).isEqualTo(CONNECTOR_ID);
            assertThat(c.getLockedStake()).isEqualTo(100L);
            assertThat(c.getDeleted()).isFalse();
        });
    }

    @Test
    void getConnectorsByIdWithDeleted() {
        // given
        final var request = ClprConnectorsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .connectorId(new ClprId(CONNECTOR_ID))
                .deleted(false)
                .build();

        // when
        service.getConnectors(request);

        // then
        verify(connectorRepository)
                .findByChannelIdAndConnectorIdAndTimestampBetween(CHANNEL_ID, CONNECTOR_ID, 0L, Long.MAX_VALUE, false);
    }

    @Test
    void getConnectorsByIdAsOfTimestamp() {
        // given: eq becomes lte, so the as-of range is (0, 150]
        final var request = ClprConnectorsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .connectorId(new ClprId(CONNECTOR_ID))
                .deleted(true)
                .timestamp(timestamp(param(RangeOperator.EQ, 150L)))
                .build();

        // when
        service.getConnectors(request);

        // then
        verify(connectorRepository)
                .findByChannelIdAndConnectorIdAndTimestampBetween(CHANNEL_ID, CONNECTOR_ID, 0L, 150L, true);
    }

    @Test
    void getConnectorsList() {
        // given
        when(connectorRepository.findAllByChannelIdAndCreatedTimestampBetween(
                        CHANNEL_ID, 0L, Long.MAX_VALUE, null, Direction.DESC, 25))
                .thenReturn(List.of(connector(false), connector(true)));

        // when / then
        assertThat(service.getConnectors(ClprConnectorsRequest.builder()
                        .channelId(new ClprId(CHANNEL_ID))
                        .build()))
                .extracting(c -> c.getDeleted())
                .containsExactly(false, true);
    }

    @Test
    void getConnectorsListWithDeletedAndOrder() {
        // given
        final var request = ClprConnectorsRequest.builder()
                .channelId(new ClprId(CHANNEL_ID))
                .order(Direction.ASC)
                .deleted(true)
                .timestamp(timestamp(param(RangeOperator.GTE, 100L), param(RangeOperator.LT, 200L)))
                .build();

        // when
        service.getConnectors(request);

        // then
        verify(connectorRepository)
                .findAllByChannelIdAndCreatedTimestampBetween(CHANNEL_ID, 100L, 199L, true, Direction.ASC, 25);
    }

    private static ClprChannel channel(int status) {
        return item(CHANNEL_ID, 0L, status);
    }

    private static ClprConnector connector(boolean deleted) {
        return ClprConnector.builder()
                .channelId(CHANNEL_ID)
                .connectorId(CONNECTOR_ID)
                .createdTimestamp(1_000L)
                .lockedStake(100L)
                .deleted(deleted)
                .build();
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
}

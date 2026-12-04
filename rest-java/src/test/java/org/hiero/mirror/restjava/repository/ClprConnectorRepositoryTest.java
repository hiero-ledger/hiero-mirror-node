// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnectorStatus;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;

@RequiredArgsConstructor
final class ClprConnectorRepositoryTest extends RestJavaIntegrationTest {

    private final ClprConnectorRepository repository;

    @Test
    void findByChannelIdAndConnectorIdWithOpenBoundsReturnsCurrentState() {
        // given
        final var connector = persistConnector(domainBuilder.bytes(32), 100L, ClprConnectorStatus.ACTIVE);
        persistConnector(connector.getChannelId(), 200L, ClprConnectorStatus.ACTIVE);

        // when / then
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        connector.getChannelId(), connector.getConnectorId(), 0L, Long.MAX_VALUE, null))
                .containsExactly(connector);
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        domainBuilder.bytes(32), connector.getConnectorId(), 0L, Long.MAX_VALUE, null))
                .isEmpty();
    }

    @Test
    void findByChannelIdAndConnectorIdAndTimestampBetweenSelectsVersionInEffect() {
        // given: ACTIVE in [100, 200), then DELETED from 200
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        persistHistory(channelId, connectorId, ClprConnectorStatus.ACTIVE, Range.closedOpen(100L, 200L));
        persistConnector(channelId, connectorId, 100L, ClprConnectorStatus.DELETED, Range.atLeast(200L));

        // when / then
        assertStatus(channelId, connectorId, 150L, ClprConnectorStatus.ACTIVE);
        assertStatus(channelId, connectorId, 200L, ClprConnectorStatus.DELETED);
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId, connectorId, 150L, 150L, "DELETED"))
                .isEmpty();
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(channelId, connectorId, 0L, 99L, null))
                .isEmpty();
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId, connectorId, 0L, Long.MAX_VALUE, null))
                .extracting(ClprConnector::getStatus)
                .containsExactly(ClprConnectorStatus.DELETED);
    }

    @Test
    void findAllByChannelIdAndCreatedTimestampBetween() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var active = persistConnector(channelId, 100L, ClprConnectorStatus.ACTIVE);
        final var active2 = persistConnector(channelId, 200L, ClprConnectorStatus.ACTIVE);
        final var deleted = persistConnector(channelId, 300L, ClprConnectorStatus.DELETED);
        persistConnector(domainBuilder.bytes(32), 150L, ClprConnectorStatus.ACTIVE); // another channel
        final var all = Long.MAX_VALUE;

        // when / then
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(
                        channelId, 0L, all, null, Direction.DESC, 25))
                .containsExactly(deleted, active2, active);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(channelId, 0L, all, null, Direction.ASC, 2))
                .containsExactly(active, active2);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(
                        channelId, 150L, 250L, null, Direction.DESC, 25))
                .containsExactly(active2);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(
                        channelId, 0L, all, "ACTIVE", Direction.DESC, 25))
                .containsExactly(active2, active);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(
                        channelId, 0L, all, "DELETED", Direction.DESC, 25))
                .containsExactly(deleted);
    }

    private void assertStatus(byte[] channelId, byte[] connectorId, long timestamp, ClprConnectorStatus expected) {
        final List<ClprConnector> actual = repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                channelId, connectorId, timestamp, timestamp, null);
        assertThat(actual).extracting(ClprConnector::getStatus).containsExactly(expected);
    }

    private ClprConnector persistConnector(byte[] channelId, long createdTimestamp, ClprConnectorStatus status) {
        return persistConnector(
                channelId, domainBuilder.bytes(32), createdTimestamp, status, Range.atLeast(createdTimestamp));
    }

    private ClprConnector persistConnector(
            byte[] channelId,
            byte[] connectorId,
            long createdTimestamp,
            ClprConnectorStatus status,
            Range<Long> timestampRange) {
        return domainBuilder
                .clprConnector()
                .customize(b -> b.channelId(channelId)
                        .connectorId(connectorId)
                        .createdTimestamp(createdTimestamp)
                        .status(status)
                        .timestampRange(timestampRange))
                .persist();
    }

    private void persistHistory(
            byte[] channelId, byte[] connectorId, ClprConnectorStatus status, Range<Long> timestampRange) {
        domainBuilder
                .clprConnectorHistory()
                .customize(b -> b.channelId(channelId)
                        .connectorId(connectorId)
                        .createdTimestamp(100L)
                        .status(status)
                        .timestampRange(timestampRange))
                .persist();
    }
}

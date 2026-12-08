// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import java.util.Arrays;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@RequiredArgsConstructor
final class ClprChannelRepositoryTest extends RestJavaIntegrationTest {

    private static final int LIMIT = 2;

    private final ClprChannelRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    @Test
    void findByChannelIdAndTimestampBetweenCurrentOnly() {
        // given
        final var channel = persistChannel(100L, ClprChannelStatus.ACTIVE);
        persistChannel(100L, ClprChannelStatus.ACTIVE); // another channel with the same timestamps

        // when
        final var actual = repository.findByChannelIdAndTimestampBetween(channel.getChannelId(), 100L, 100L, null);

        // then
        assertThat(ids(actual)).containsExactly(channel.getChannelId());
    }

    @Test
    void findByChannelIdAndTimestampBetweenSelectsVersionInEffect() {
        // given: ACTIVE in [100, 200), PAUSED in [200, 300), CLOSING from 300
        final var channelId = domainBuilder.bytes(32);
        persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
        persistHistory(channelId, ClprChannelStatus.PAUSED, Range.closedOpen(200L, 300L));
        persistChannel(channelId, 100L, ClprChannelStatus.CLOSING, Range.atLeast(300L));

        // when / then
        assertStatuses(channelId, 150L, 150L, null, ClprChannelStatus.ACTIVE);
        assertStatuses(channelId, 250L, 250L, null, ClprChannelStatus.PAUSED);
        assertStatuses(channelId, 350L, 350L, null, ClprChannelStatus.CLOSING);
    }

    @Test
    void findByChannelIdAndTimestampBetweenBoundaries() {
        // given: the range upper bound is exclusive and the lower bound is inclusive
        final var channelId = domainBuilder.bytes(32);
        persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
        persistChannel(channelId, 100L, ClprChannelStatus.PAUSED, Range.atLeast(200L));

        // when / then
        assertStatuses(channelId, 100L, 100L, null, ClprChannelStatus.ACTIVE);
        assertStatuses(channelId, 199L, 199L, null, ClprChannelStatus.ACTIVE);
        assertStatuses(channelId, 200L, 200L, null, ClprChannelStatus.PAUSED);
        assertStatuses(channelId, 0L, 99L, null); // before the channel existed
    }

    @Test
    void findByChannelIdAndTimestampBetweenReturnsLatestWhenBoundsSpanVersions() {
        // given
        final var channelId = domainBuilder.bytes(32);
        persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
        persistChannel(channelId, 100L, ClprChannelStatus.PAUSED, Range.atLeast(200L));

        // when / then
        assertStatuses(channelId, 0L, Long.MAX_VALUE, null, ClprChannelStatus.PAUSED);
        assertStatuses(channelId, 150L, 250L, null, ClprChannelStatus.PAUSED);
    }

    @Test
    void findByChannelIdAndTimestampBetweenFiltersByStatusAfterPickingVersion() {
        // given
        final var channelId = domainBuilder.bytes(32);
        persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
        persistChannel(channelId, 100L, ClprChannelStatus.PAUSED, Range.atLeast(200L));

        // when / then
        assertStatuses(channelId, 150L, 150L, ClprChannelStatus.ACTIVE, ClprChannelStatus.ACTIVE);
        assertStatuses(channelId, 150L, 150L, ClprChannelStatus.PAUSED);
        assertStatuses(channelId, 250L, 250L, ClprChannelStatus.PAUSED, ClprChannelStatus.PAUSED);
        // the latest version in the bounds is PAUSED, so ACTIVE isn't returned even though an older version matches
        assertStatuses(channelId, 0L, Long.MAX_VALUE, ClprChannelStatus.ACTIVE);
    }

    @Test
    void findByChannelIdAndTimestampBetweenUnknownChannel() {
        // given
        persistChannel(100L, ClprChannelStatus.ACTIVE);

        // when
        final var actual =
                repository.findByChannelIdAndTimestampBetween(domainBuilder.bytes(32), 0L, Long.MAX_VALUE, null);

        // then
        assertThat(actual).isEmpty();
    }

    @Test
    void findAllByCreatedTimestampBetweenFiltersByStatus() {
        // given
        final var active = persistChannel(100L, ClprChannelStatus.ACTIVE);
        persistChannel(200L, ClprChannelStatus.PAUSED);

        // when
        final var actual = repository.findAllByCreatedTimestampBetween(
                0L, Long.MAX_VALUE, ClprChannelStatus.ACTIVE.getNumber(), Direction.ASC, 10);

        // then
        assertThat(ids(actual)).containsExactly(active.getChannelId());
    }

    @ParameterizedTest
    @EnumSource(Direction.class)
    void findAllByCreatedTimestampBetween(Direction order) {
        // given
        persistChannel(100L, ClprChannelStatus.ACTIVE); // out of range
        final var channel1 = persistChannel(200L, ClprChannelStatus.ACTIVE);
        final var channel2 = persistChannel(300L, ClprChannelStatus.PAUSED);
        final var channel3 = persistChannel(400L, ClprChannelStatus.CLOSED);
        persistChannel(500L, ClprChannelStatus.ACTIVE); // out of range

        final var expected =
                order.isAscending() ? List.of(channel1, channel2, channel3) : List.of(channel3, channel2, channel1);

        // when
        final var actual = repository.findAllByCreatedTimestampBetween(200L, 400L, null, order, 10);

        // then
        assertThat(ids(actual)).containsExactlyElementsOf(channelIds(expected));
    }

    @Test
    void findAllByCreatedTimestampBetweenWithStatus() {
        // given
        persistChannel(100L, ClprChannelStatus.ACTIVE);
        final var paused = persistChannel(200L, ClprChannelStatus.PAUSED);
        persistChannel(300L, ClprChannelStatus.CLOSED);

        // when
        final var actual = repository.findAllByCreatedTimestampBetween(
                0L, Long.MAX_VALUE, ClprChannelStatus.PAUSED.getNumber(), Direction.ASC, 10);

        // then
        assertThat(ids(actual)).containsExactly(paused.getChannelId());
    }

    @Test
    void findAllByCreatedTimestampBetweenIgnoresHistory() {
        // given: a channel that changed status has a history row with the same created_timestamp
        final var channelId = domainBuilder.bytes(32);
        persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
        final var current = persistChannel(channelId, 100L, ClprChannelStatus.PAUSED, Range.atLeast(200L));

        // when
        final var actual = repository.findAllByCreatedTimestampBetween(0L, Long.MAX_VALUE, null, Direction.ASC, 10);

        // then
        assertThat(ids(actual)).containsExactly(current.getChannelId());
    }

    @ParameterizedTest
    @EnumSource(Direction.class)
    void findAllByCreatedTimestampBetweenRespectsOrderAndLimit(Direction order) {
        // given
        final var channel1 = persistChannel(100L, ClprChannelStatus.ACTIVE);
        final var channel2 = persistChannel(200L, ClprChannelStatus.ACTIVE);
        final var channel3 = persistChannel(300L, ClprChannelStatus.ACTIVE);
        final var channel4 = persistChannel(400L, ClprChannelStatus.ACTIVE);

        final var all = order.isAscending()
                ? List.of(channel1, channel2, channel3, channel4)
                : List.of(channel4, channel3, channel2, channel1);

        // when
        final var actual = repository.findAllByCreatedTimestampBetween(0L, Long.MAX_VALUE, null, order, LIMIT);

        // then
        assertThat(ids(actual)).containsExactlyElementsOf(channelIds(all.subList(0, LIMIT)));
    }

    private static List<byte[]> channelIds(List<ClprChannel> channels) {
        return channels.stream().map(ClprChannel::getChannelId).toList();
    }

    private static List<byte[]> ids(List<ClprChannel> data) {
        return data.stream().map(ClprChannel::getChannelId).toList();
    }

    private void assertStatuses(
            byte[] channelId,
            long lowerBound,
            long upperBound,
            @Nullable ClprChannelStatus statusFilter,
            ClprChannelStatus... expected) {
        final var status = statusFilter != null ? statusFilter.getNumber() : null;
        final var actual = repository.findByChannelIdAndTimestampBetween(channelId, lowerBound, upperBound, status);
        assertThat(actual)
                .extracting(ClprChannel::getStatus)
                .containsExactly(Arrays.stream(expected)
                        .map(ClprChannelStatus::getNumber)
                        .toArray(Integer[]::new));
    }

    private ClprChannel persistChannel(long createdTimestamp, ClprChannelStatus status) {
        return persistChannel(domainBuilder.bytes(32), createdTimestamp, status, Range.atLeast(createdTimestamp));
    }

    private ClprChannel persistChannel(
            byte[] channelId, long createdTimestamp, ClprChannelStatus status, Range<Long> timestampRange) {
        return domainBuilder
                .clprChannel()
                .customize(b -> b.channelId(channelId)
                        .createdTimestamp(createdTimestamp)
                        .status(status.getNumber())
                        .timestampRange(timestampRange))
                .persist();
    }

    /** Persists a history row for a channel created at the lower bound of the range. */
    private void persistHistory(byte[] channelId, ClprChannelStatus status, Range<Long> timestampRange) {
        domainBuilder
                .clprChannelHistory()
                .customize(b -> b.channelId(channelId)
                        .createdTimestamp(100L)
                        .status(status.getNumber())
                        .timestampRange(timestampRange))
                .persist();
    }

    @Test
    void asOfQueryUsesHistoryGistIndex() {
        // when: sequential scans are disabled since the table is empty, so the plan shows how the index is used
        final var plan = explain("""
                select * from clpr_channel_history
                where channel_id = ?
                and timestamp_range && int8range(?, least(cast(? as bigint), 9223372036854775806), '[]')
                """, domainBuilder.bytes(32), 0L, Long.MAX_VALUE);

        // then
        // the range overlap has to be part of the index condition, not just a filter on the rows the index returns
        assertThat(plan)
                .contains("clpr_channel_history__channel_id_timestamp_range")
                .containsPattern("Index Cond:.*timestamp_range &&");
    }

    private String explain(String sql, Object... args) {
        return transactionTemplate.execute(status -> {
            jdbcTemplate.execute("set local enable_seqscan = off");
            return String.join("\n", jdbcTemplate.queryForList("explain " + sql, String.class, args));
        });
    }
}

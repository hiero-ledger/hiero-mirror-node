// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.restjava.RestJavaIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@RequiredArgsConstructor
final class ClprConnectorRepositoryTest extends RestJavaIntegrationTest {

    private final ClprConnectorRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    @Test
    void findByChannelIdAndConnectorIdWithOpenBoundsReturnsCurrentState() {
        // given
        final var connector = persistConnector(domainBuilder.bytes(32), 100L, false);
        persistConnector(connector.getChannelId(), 200L, false);

        // when / then
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        connector.getChannelId(), connector.getConnectorId(), 0L, Long.MAX_VALUE))
                .containsExactly(connector);
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        domainBuilder.bytes(32), connector.getConnectorId(), 0L, Long.MAX_VALUE))
                .isEmpty();
    }

    @Test
    void findByChannelIdAndConnectorIdAndTimestampBetweenSelectsVersionInEffect() {
        // given: ACTIVE in [100, 200), then DELETED from 200
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        persistHistory(channelId, connectorId, false, Range.closedOpen(100L, 200L));
        persistConnector(channelId, connectorId, 100L, true, Range.atLeast(200L));

        // when / then
        assertStatus(channelId, connectorId, 150L, false);
        assertStatus(channelId, connectorId, 200L, true);
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(channelId, connectorId, 0L, 99L))
                .isEmpty();
        assertThat(repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId, connectorId, 0L, Long.MAX_VALUE))
                .extracting(ClprConnector::getDeleted)
                .containsExactly(true);
    }

    @Test
    void findAllByChannelIdAndCreatedTimestampBetween() {
        // given
        final var channelId = domainBuilder.bytes(32);
        final var active = persistConnector(channelId, 100L, false);
        final var active2 = persistConnector(channelId, 200L, false);
        final var deleted = persistConnector(channelId, 300L, true);
        persistConnector(domainBuilder.bytes(32), 150L, false); // another channel
        final var all = Long.MAX_VALUE;

        // when / then
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(channelId, 0L, all, Direction.DESC, 25))
                .containsExactly(deleted, active2, active);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(channelId, 0L, all, Direction.ASC, 2))
                .containsExactly(active, active2);
        assertThat(repository.findAllByChannelIdAndCreatedTimestampBetween(channelId, 150L, 250L, Direction.DESC, 25))
                .containsExactly(active2);
    }

    private void assertStatus(byte[] channelId, byte[] connectorId, long timestamp, boolean expected) {
        final List<ClprConnector> actual = repository.findByChannelIdAndConnectorIdAndTimestampBetween(
                channelId, connectorId, timestamp, timestamp);
        assertThat(actual).extracting(ClprConnector::getDeleted).containsExactly(expected);
    }

    private ClprConnector persistConnector(byte[] channelId, long createdTimestamp, boolean deleted) {
        return persistConnector(
                channelId, domainBuilder.bytes(32), createdTimestamp, deleted, Range.atLeast(createdTimestamp));
    }

    private ClprConnector persistConnector(
            byte[] channelId, byte[] connectorId, long createdTimestamp, boolean deleted, Range<Long> timestampRange) {
        return domainBuilder
                .clprConnector()
                .customize(b -> b.channelId(channelId)
                        .connectorId(connectorId)
                        .createdTimestamp(createdTimestamp)
                        .deleted(deleted)
                        .timestampRange(timestampRange))
                .persist();
    }

    private void persistHistory(byte[] channelId, byte[] connectorId, boolean deleted, Range<Long> timestampRange) {
        domainBuilder
                .clprConnectorHistory()
                .customize(b -> b.channelId(channelId)
                        .connectorId(connectorId)
                        .createdTimestamp(100L)
                        .deleted(deleted)
                        .timestampRange(timestampRange))
                .persist();
    }

    @Test
    void asOfQueryUsesHistoryGistIndex() {
        // when: sequential scans are disabled since the table is empty, so the plan shows how the index is used
        final var plan = explain("""
                select * from clpr_connector_history
                where channel_id = ? and connector_id = ?
                and timestamp_range && int8range(?, least(cast(? as bigint), 9223372036854775806), '[]')
                """, domainBuilder.bytes(32), domainBuilder.bytes(32), 0L, Long.MAX_VALUE);

        // then
        // the range overlap has to be part of the index condition, not just a filter on the rows the index returns
        assertThat(plan)
                .contains("clpr_connector_history__channel_connector_timestamp_range")
                .containsPattern("Index Cond:.*timestamp_range &&");
    }

    private String explain(String sql, Object... args) {
        return transactionTemplate.execute(status -> {
            jdbcTemplate.execute("set local enable_seqscan = off");
            return String.join("\n", jdbcTemplate.queryForList("explain " + sql, String.class, args));
        });
    }
}

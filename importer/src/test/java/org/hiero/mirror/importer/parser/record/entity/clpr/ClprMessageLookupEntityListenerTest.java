// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity.clpr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.importer.TestUtils.plus;

import com.google.common.collect.Range;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.StreamType;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.db.TimePartition;
import org.hiero.mirror.importer.db.TimePartitionService;
import org.hiero.mirror.importer.parser.record.RecordStreamFileListener;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.repository.ClprMessageLookupRepository;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.springframework.transaction.support.TransactionTemplate;

@RequiredArgsConstructor
final class ClprMessageLookupEntityListenerTest extends ImporterIntegrationTest {

    private static final String CLPR_MESSAGE_TABLE_NAME = "clpr_message";

    private final EntityListener entityListener;
    private final EntityProperties entityProperties;
    private List<TimePartition> partitions;
    private final RecordStreamFileListener recordStreamFileListener;
    private final ClprMessageLookupRepository repository;
    private final TimePartitionService timePartitionService;
    private final TransactionTemplate transactionTemplate;

    @Test
    void connectorsShareChannelLookup() {
        // given
        final var partition = partitions.get(0);
        final long start = partition.getTimestampRange().upperEndpoint() - 1000L;
        final var channelId = domainBuilder.bytes(32);
        final var connectorId1 = domainBuilder.bytes(32);
        final var connectorId2 = domainBuilder.bytes(32);
        final var messages = List.of(
                message(channelId, connectorId1, 1, start),
                message(channelId, connectorId2, 2, start + 1),
                message(channelId, connectorId1, 3, start + 2),
                message(channelId, connectorId1, 4, start + 3));

        // when
        completeFileAndSucceed(messages, recordFile(start));

        // then
        assertThat(repository.findAll())
                .containsExactlyInAnyOrder(
                        channelLookup(partition, channelId, 1, 4, 4, start, start + 3),
                        lookup(partition, channelId, connectorId1, 1, 4, 3, start, start + 3),
                        lookup(partition, channelId, connectorId2, 2, 2, 1, start + 1, start + 1));
    }

    @Test
    void disabled() {
        // given
        entityProperties.getPersist().setClpr(false);
        final var channelId = domainBuilder.bytes(32);
        final long timestamp = partitions.get(0).getTimestampRange().lowerEndpoint() + 1;

        // when
        completeFileAndSucceed(
                List.of(message(channelId, domainBuilder.bytes(32), 1, timestamp)), recordFile(timestamp));

        // then
        assertThat(repository.count()).isZero();
    }

    @Test
    void failThenReprocess() {
        // given
        final var partition = partitions.get(0);
        final long timestamp = partition.getTimestampRange().upperEndpoint() - 1000L;
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var messages = List.of(
                message(channelId, connectorId, 1, timestamp), message(channelId, connectorId, 2, timestamp + 1));
        final var recordFile = recordFile(timestamp);

        // when
        completeFile(messages, recordFile, false);
        parserContext.clear();

        // then
        assertThat(repository.count()).isZero();

        // when
        completeFileAndSucceed(messages, recordFile);

        // then
        assertThat(repository.findAll())
                .containsExactlyInAnyOrder(
                        channelLookup(partition, channelId, 1, 2, 2, timestamp, timestamp + 1),
                        lookup(partition, channelId, connectorId, 1, 2, 2, timestamp, timestamp + 1));
    }

    @NullAndEmptySource
    @ParameterizedTest
    void messagesWithoutConnectorOnlyUpdateChannelLookup(final byte @Nullable [] connectorId) {
        // given
        final var partition = partitions.get(0);
        final long start = partition.getTimestampRange().upperEndpoint() - 1000L;
        final var channelId = domainBuilder.bytes(32);
        final var messages =
                List.of(message(channelId, connectorId, 1, start), message(channelId, connectorId, 2, start + 1));

        // when
        completeFileAndSucceed(messages, recordFile(start));

        // then
        assertThat(repository.findAll())
                .containsExactly(channelLookup(partition, channelId, 1, 2, 2, start, start + 1));
    }

    @Test
    void noMessages() {
        completeFileAndSucceed(
                Collections.emptyList(), recordFile(partitions.get(0).getEnd()));
        assertThat(repository.count()).isZero();
    }

    @BeforeEach
    void setup() {
        entityProperties.getPersist().setClpr(true);
        partitions = timePartitionService.getTimePartitions(CLPR_MESSAGE_TABLE_NAME);
        assertThat(partitions).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void spanExistingLookup() {
        // given
        final var partition = partitions.get(0);
        final long start = partition.getTimestampRange().upperEndpoint() - 1000L;
        final var channelId = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        persistLookup(partition, channelId, ClprMessageLookup.NO_CONNECTOR_ID, 1, 2, 2, start - 100L, start - 50L);
        persistLookup(partition, channelId, connectorId, 1, 2, 2, start - 100L, start - 50L);

        // when
        completeFileAndSucceed(
                List.of(message(channelId, connectorId, 3, start), message(channelId, connectorId, 4, start + 1)),
                recordFile(start));

        // then
        assertThat(repository.findAll())
                .containsExactlyInAnyOrder(
                        channelLookup(partition, channelId, 1, 4, 4, start - 100L, start + 1),
                        lookup(partition, channelId, connectorId, 1, 4, 4, start - 100L, start + 1));
    }

    @Test
    void spanningTwoPartitions() {
        // given
        final var partition1 = partitions.get(0);
        final var partition2 = partitions.get(1);
        final long partition2From = partition2.getTimestampRange().lowerEndpoint();
        final long start = partition2From - 1000L;
        final var channelId1 = domainBuilder.bytes(32);
        final var channelId2 = domainBuilder.bytes(32);
        final var connectorId = domainBuilder.bytes(32);
        final var messages = List.of(
                // first partition
                message(channelId1, connectorId, 1, start),
                message(channelId1, null, 2, start + 1),
                message(channelId2, connectorId, 1, start + 2),
                // second partition
                message(channelId1, connectorId, 3, partition2From),
                message(channelId2, null, 2, partition2From + 1),
                message(channelId2, connectorId, 3, partition2From + 2));

        // when
        completeFileAndSucceed(messages, recordFile(start));

        // then
        assertThat(repository.findAll())
                .containsExactlyInAnyOrder(
                        channelLookup(partition1, channelId1, 1, 2, 2, start, start + 1),
                        lookup(partition1, channelId1, connectorId, 1, 1, 1, start, start),
                        channelLookup(partition1, channelId2, 1, 1, 1, start + 2, start + 2),
                        lookup(partition1, channelId2, connectorId, 1, 1, 1, start + 2, start + 2),
                        channelLookup(partition2, channelId1, 3, 3, 1, partition2From, partition2From),
                        lookup(partition2, channelId1, connectorId, 3, 3, 1, partition2From, partition2From),
                        channelLookup(partition2, channelId2, 2, 3, 2, partition2From + 1, partition2From + 2),
                        lookup(partition2, channelId2, connectorId, 3, 3, 1, partition2From + 2, partition2From + 2));
    }

    @AfterEach
    void teardown() {
        entityProperties.getPersist().setClpr(true);
    }

    private ClprMessageLookup channelLookup(
            TimePartition partition,
            byte[] channelId,
            long firstMessageId,
            long lastMessageId,
            long messageCount,
            long firstTimestamp,
            long lastTimestamp) {
        return lookup(
                partition,
                channelId,
                ClprMessageLookup.NO_CONNECTOR_ID,
                firstMessageId,
                lastMessageId,
                messageCount,
                firstTimestamp,
                lastTimestamp);
    }

    private void completeFile(List<ClprMessage> messages, RecordFile recordFile, boolean success) {
        transactionTemplate.executeWithoutResult(s -> {
            messages.forEach(entityListener::onClprMessage);
            if (success) {
                recordStreamFileListener.onEnd(recordFile);
            } else {
                s.setRollbackOnly();
            }
        });
    }

    private void completeFileAndSucceed(List<ClprMessage> messages, RecordFile recordFile) {
        completeFile(messages, recordFile, true);
    }

    private ClprMessageLookup lookup(
            TimePartition partition,
            byte[] channelId,
            byte[] connectorId,
            long firstMessageId,
            long lastMessageId,
            long messageCount,
            long firstTimestamp,
            long lastTimestamp) {
        return ClprMessageLookup.builder()
                .channelId(channelId)
                .connectorId(connectorId)
                .firstMessageId(firstMessageId)
                .lastMessageId(lastMessageId)
                .messageCount(messageCount)
                .partition(partition.getName())
                .timestampRange(Range.closedOpen(firstTimestamp, lastTimestamp + 1))
                .build();
    }

    private ClprMessage message(
            byte[] channelId, byte @Nullable [] connectorId, long messageId, long consensusTimestamp) {
        return domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(connectorId)
                        .consensusTimestamp(consensusTimestamp)
                        .messageId(messageId))
                .get();
    }

    private void persistLookup(
            TimePartition partition,
            byte[] channelId,
            byte[] connectorId,
            long firstMessageId,
            long lastMessageId,
            long messageCount,
            long firstTimestamp,
            long lastTimestamp) {
        final var lookup = lookup(
                partition,
                channelId,
                connectorId,
                firstMessageId,
                lastMessageId,
                messageCount,
                firstTimestamp,
                lastTimestamp);
        domainBuilder
                .clprMessageLookup()
                .customize(l -> l.channelId(lookup.getChannelId())
                        .connectorId(lookup.getConnectorId())
                        .firstMessageId(lookup.getFirstMessageId())
                        .lastMessageId(lookup.getLastMessageId())
                        .messageCount(lookup.getMessageCount())
                        .partition(lookup.getPartition())
                        .timestampRange(lookup.getTimestampRange()))
                .persist();
    }

    private RecordFile recordFile(long consensusStart) {
        return domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(consensusStart)
                        .consensusEnd(plus(consensusStart, StreamType.RECORD.getFileCloseInterval())))
                .get();
    }
}

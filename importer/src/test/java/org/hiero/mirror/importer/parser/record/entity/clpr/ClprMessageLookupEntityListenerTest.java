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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

@RequiredArgsConstructor
class ClprMessageLookupEntityListenerTest extends ImporterIntegrationTest {

    private static final String CLPR_MESSAGE_TABLE_NAME = "clpr_message";

    private final EntityListener entityListener;
    private final EntityProperties entityProperties;
    private List<TimePartition> partitions;
    private final RecordStreamFileListener recordStreamFileListener;
    private final ClprMessageLookupRepository repository;
    private final TimePartitionService timePartitionService;
    private final TransactionTemplate transactionTemplate;

    @Test
    void disabled() {
        // given
        entityProperties.getPersist().setClpr(false);
        final var channelId = domainBuilder.bytes(32);
        final long timestamp = partitions.get(0).getTimestampRange().lowerEndpoint() + 1;

        // when
        completeFileAndSucceed(List.of(message(channelId, 1, timestamp)), recordFile(timestamp));

        // then
        assertThat(repository.count()).isZero();
    }

    @Test
    void failThenReprocess() {
        // given
        final var partition = partitions.get(0);
        final long timestamp = partition.getTimestampRange().upperEndpoint() - 1000L;
        final var channelId = domainBuilder.bytes(32);
        final var messages = List.of(message(channelId, 1, timestamp), message(channelId, 2, timestamp + 1));
        final var recordFile = recordFile(timestamp);

        // when
        completeFile(messages, recordFile, false);
        parserContext.clear();

        // then
        assertThat(repository.count()).isZero();

        // when
        completeFileAndSucceed(messages, recordFile);

        // then
        assertThat(repository.findAll()).containsExactly(lookup(partition, channelId, 1, 2, timestamp, timestamp + 1));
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
        domainBuilder
                .clprMessageLookup()
                .customize(l -> l.channelId(channelId)
                        .messageIdRange(Range.closedOpen(1L, 3L))
                        .partition(partition.getName())
                        .timestampRange(Range.closedOpen(start - 100L, start - 50L)))
                .persist();

        // when
        completeFileAndSucceed(
                List.of(message(channelId, 3, start), message(channelId, 4, start + 1)), recordFile(start));

        // then
        assertThat(repository.findAll()).containsExactly(lookup(partition, channelId, 1, 4, start - 100L, start + 1));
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
        final var messages = List.of(
                // first partition
                message(channelId1, 1, start),
                message(channelId1, 2, start + 1),
                message(channelId2, 1, start + 2),
                // second partition
                message(channelId1, 3, partition2From),
                message(channelId2, 2, partition2From + 1),
                message(channelId2, 3, partition2From + 2));

        // when
        completeFileAndSucceed(messages, recordFile(start));

        // then
        assertThat(repository.findAll())
                .containsExactlyInAnyOrder(
                        lookup(partition1, channelId1, 1, 2, start, start + 1),
                        lookup(partition1, channelId2, 1, 1, start + 2, start + 2),
                        lookup(partition2, channelId1, 3, 3, partition2From, partition2From),
                        lookup(partition2, channelId2, 2, 3, partition2From + 1, partition2From + 2));
    }

    @AfterEach
    void teardown() {
        entityProperties.getPersist().setClpr(true);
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
            long firstMessageId,
            long lastMessageId,
            long firstTimestamp,
            long lastTimestamp) {
        return ClprMessageLookup.builder()
                .channelId(channelId)
                .messageIdRange(Range.closedOpen(firstMessageId, lastMessageId + 1))
                .partition(partition.getName())
                .timestampRange(Range.closedOpen(firstTimestamp, lastTimestamp + 1))
                .build();
    }

    private ClprMessage message(byte[] channelId, long messageId, long consensusTimestamp) {
        return domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .consensusTimestamp(consensusTimestamp)
                        .messageId(messageId))
                .get();
    }

    private RecordFile recordFile(long consensusStart) {
        return domainBuilder
                .recordFile()
                .customize(r -> r.consensusStart(consensusStart)
                        .consensusEnd(plus(consensusStart, StreamType.RECORD.getFileCloseInterval())))
                .get();
    }
}

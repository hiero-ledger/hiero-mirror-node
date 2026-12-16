// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity.topic;

import jakarta.inject.Named;
import org.hiero.mirror.common.domain.topic.TopicMessage;
import org.hiero.mirror.common.domain.topic.TopicMessageLookup;
import org.hiero.mirror.importer.db.TimePartitionService;
import org.hiero.mirror.importer.exception.ImporterException;
import org.hiero.mirror.importer.parser.record.RecordParserProperties;
import org.hiero.mirror.importer.parser.record.entity.AbstractPartitionLookupEntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.entity.ParserContext;
import org.springframework.core.annotation.Order;

@Named
@Order(4)
public class TopicMessageLookupEntityListener extends AbstractPartitionLookupEntityListener {

    private final EntityProperties entityProperties;
    private final RecordParserProperties parserProperties;

    TopicMessageLookupEntityListener(
            final EntityProperties entityProperties,
            final ParserContext parserContext,
            final TimePartitionService timePartitionService,
            final RecordParserProperties parserProperties) {
        super(parserContext, "topic_message", timePartitionService);
        this.entityProperties = entityProperties;
        this.parserProperties = parserProperties;
    }

    @Override
    public boolean isEnabled() {
        final var persistProperties = entityProperties.getPersist();
        if (!(parserProperties.isEnabled()
                && persistProperties.isTopics()
                && persistProperties.isTopicMessageLookups())) {
            return false;
        }

        return hasTimePartitions();
    }

    @Override
    public void onTopicMessage(TopicMessage topicMessage) throws ImporterException {
        final var partition = findPartition(topicMessage.getConsensusTimestamp());
        if (partition == null) {
            return;
        }

        mergeLookup(
                TopicMessageLookup.from(partition, topicMessage),
                TopicMessageLookup::getId,
                this::mergeTopicMessageLookup);
    }

    private TopicMessageLookup mergeTopicMessageLookup(TopicMessageLookup cached, TopicMessageLookup newValue) {
        cached.setSequenceNumberRange(cached.getSequenceNumberRange().span(newValue.getSequenceNumberRange()));
        cached.setTimestampRange(cached.getTimestampRange().span(newValue.getTimestampRange()));
        return cached;
    }
}

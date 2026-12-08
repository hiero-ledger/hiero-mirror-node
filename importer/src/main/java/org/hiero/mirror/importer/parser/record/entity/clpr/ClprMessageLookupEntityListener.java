// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity.clpr;

import jakarta.inject.Named;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.hiero.mirror.importer.db.TimePartitionService;
import org.hiero.mirror.importer.exception.ImporterException;
import org.hiero.mirror.importer.parser.record.RecordParserProperties;
import org.hiero.mirror.importer.parser.record.entity.AbstractPartitionLookupEntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.parser.record.entity.ParserContext;
import org.springframework.core.annotation.Order;

/** Maintains the per channel and partition message id and timestamp span of {@code clpr_message}. */
@Named
@Order(4)
public class ClprMessageLookupEntityListener extends AbstractPartitionLookupEntityListener {

    private final EntityProperties entityProperties;
    private final RecordParserProperties parserProperties;

    ClprMessageLookupEntityListener(
            EntityProperties entityProperties,
            ParserContext parserContext,
            RecordParserProperties parserProperties,
            TimePartitionService timePartitionService) {
        super(parserContext, "clpr_message", timePartitionService);
        this.entityProperties = entityProperties;
        this.parserProperties = parserProperties;
    }

    @Override
    public boolean isEnabled() {
        return parserProperties.isEnabled() && entityProperties.getPersist().isClpr() && hasTimePartitions();
    }

    @Override
    public void onClprMessage(ClprMessage clprMessage) throws ImporterException {
        mergeLookup(
                clprMessage.getConsensusTimestamp(),
                partition -> ClprMessageLookup.from(partition, clprMessage),
                ClprMessageLookup::getId,
                this::merge);
    }

    private ClprMessageLookup merge(ClprMessageLookup cached, ClprMessageLookup newValue) {
        cached.setMessageIdRange(cached.getMessageIdRange().span(newValue.getMessageIdRange()));
        cached.setTimestampRange(cached.getTimestampRange().span(newValue.getTimestampRange()));
        return cached;
    }
}

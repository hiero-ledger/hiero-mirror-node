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

/**
 * Maintains the per channel, per connector and partition message id span, message count and timestamp span of
 * {@code clpr_message}. Every message updates the lookup of its channel, and a message with a connector also updates
 * the lookup of the connector.
 */
@Named
@Order(4)
public class ClprMessageLookupEntityListener extends AbstractPartitionLookupEntityListener {

    private final EntityProperties entityProperties;
    private final RecordParserProperties parserProperties;

    ClprMessageLookupEntityListener(
            final EntityProperties entityProperties,
            final ParserContext parserContext,
            final RecordParserProperties parserProperties,
            final TimePartitionService timePartitionService) {
        super(parserContext, "clpr_message", timePartitionService);
        this.entityProperties = entityProperties;
        this.parserProperties = parserProperties;
    }

    @Override
    public boolean isEnabled() {
        return parserProperties.isEnabled() && entityProperties.getPersist().isClpr();
    }

    @Override
    public void onClprMessage(final ClprMessage clprMessage) throws ImporterException {
        final long consensusTimestamp = clprMessage.getConsensusTimestamp();
        mergeLookup(
                consensusTimestamp,
                partition -> ClprMessageLookup.forChannel(partition, clprMessage),
                ClprMessageLookup::getId,
                this::merge);

        // An empty connector id is the key of the channel's own lookup, so it must not be treated as a connector
        final var connectorId = clprMessage.getConnectorId();
        if (connectorId == null || connectorId.length == 0) {
            return;
        }

        mergeLookup(
                consensusTimestamp,
                partition -> ClprMessageLookup.forConnector(partition, clprMessage),
                ClprMessageLookup::getId,
                this::merge);
    }

    private ClprMessageLookup merge(final ClprMessageLookup cached, final ClprMessageLookup newValue) {
        cached.setFirstMessageId(Math.min(cached.getFirstMessageId(), newValue.getFirstMessageId()));
        cached.setLastMessageId(Math.max(cached.getLastMessageId(), newValue.getLastMessageId()));
        cached.setMessageCount(cached.getMessageCount() + newValue.getMessageCount());
        cached.setTimestampRange(cached.getTimestampRange().span(newValue.getTimestampRange()));
        return cached;
    }
}

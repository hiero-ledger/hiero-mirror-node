// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.valueOf;

import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprConnectorsRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.exception.EntityNotFoundException;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprConnectorRepository;
import org.hiero.mirror.restjava.repository.ClprEndpointManifestRepository;
import org.hiero.mirror.restjava.repository.ClprLedgerConfigurationRepository;
import org.hiero.mirror.restjava.repository.ClprMessageLookupRepository;
import org.hiero.mirror.restjava.repository.ClprMessageRepository;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;

@Named
@RequiredArgsConstructor
final class ClprServiceImpl implements ClprService {

    /** The consensus timestamps of every partition, the upper bound is exclusive. */
    private static final Bounds ALL_TIMESTAMPS = new Bounds(0L, Long.MAX_VALUE);

    private final ClprChannelRepository channelRepository;
    private final ClprConnectorRepository connectorRepository;
    private final ClprEndpointManifestRepository endpointManifestRepository;
    private final ClprLedgerConfigurationRepository ledgerConfigurationRepository;
    private final ClprMessageLookupRepository messageLookupRepository;
    private final ClprMessageRepository messageRepository;

    @Override
    public List<ClprChannel> getChannels(ClprChannelsRequest request) {
        final var channelId = request.getChannelId();
        final var status = request.getStatus();
        final var bounds = getBounds(request.getTimestamp());
        final Integer statusNumber = status != null ? valueOf(status.name()).getNumber() : null;

        // Without a timestamp the bounds are open, so this is the channel's current state
        if (channelId != null) {
            return channelRepository.findByChannelIdAndTimestampBetween(
                    channelId.bytes(), bounds.lower(), bounds.upper(), statusNumber);
        }

        return channelRepository.findAllByCreatedTimestampBetween(
                bounds.lower(), bounds.upper(), statusNumber, request.getOrder(), request.getLimit());
    }

    @Override
    public List<ClprConnector> getConnectors(ClprConnectorsRequest request) {
        final var channelId = request.getChannelId().bytes();
        final var connectorId = request.getConnectorId();
        final var bounds = getBounds(request.getTimestamp());

        // Without a timestamp the bounds are open, so this is the connector's current state
        if (connectorId != null) {
            return connectorRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                    channelId, connectorId.bytes(), bounds.lower(), bounds.upper());
        }

        return connectorRepository.findAllByChannelIdAndCreatedTimestampBetween(
                channelId, bounds.lower(), bounds.upper(), request.getOrder(), request.getLimit());
    }

    @Override
    public ClprEndpointManifest getEndpointManifest(Bound timestamp) {
        final var bounds = getBounds(timestamp);
        final var manifest =
                endpointManifestRepository.findFirstByConsensusTimestampBetweenOrderByConsensusTimestampDesc(
                        bounds.lower(), bounds.upper());
        if (manifest == null) {
            throw new EntityNotFoundException("CLPR endpoint manifest not found");
        }

        return manifest;
    }

    @Override
    public ClprLedgerConfiguration getLedgerConfiguration(Bound timestamp) {
        final var bounds = getBounds(timestamp);
        final var configuration =
                ledgerConfigurationRepository.findFirstByConsensusTimestampBetweenOrderByConsensusTimestampDesc(
                        bounds.lower(), bounds.upper());
        if (configuration == null) {
            throw new EntityNotFoundException("CLPR ledger configuration not found");
        }

        return configuration;
    }

    @Override
    public List<ClprMessage> getMessages(ClprMessagesRequest request) {
        final var channelId = request.getChannelId().bytes();
        final var messageId = getMessageIdBounds(request.getMessageId());

        final var connectorId = request.getConnectorId();
        if (connectorId != null) {
            return getConnectorMessages(
                    channelId, connectorId.bytes(), messageId, request.getOrder(), request.getLimit());
        }

        return getChannelMessages(channelId, messageId, request.getOrder(), request.getLimit());
    }

    /** Validates the timestamp and returns its inclusive bounds. */
    private Bounds getBounds(Bound timestamp) {
        timestamp.verifyUnsupported(RangeOperator.NE);
        timestamp.verifySingleOccurrence();

        final long lowerBound = timestamp.getAdjustedLowerRangeValue();
        final long upperBound = timestamp.adjustUpperBound();
        if (lowerBound > upperBound) {
            throw new IllegalArgumentException("Invalid range provided for timestamp");
        }

        return new Bounds(lowerBound, upperBound);
    }

    /**
     * Reads a channel's messages within the message id bounds. A message id has no partition key, so all the channel's
     * rows in {@code clpr_message_lookup}, which have an empty connector id, overlapping the bounds are read, and the
     * messages are queried within the consensus timestamp span from the start of the first row to the end of the last.
     * All the overlapping rows are read, as there is a row per partition, so the span only prunes the partitions outside
     * the message id bounds, and the message query's index order and limit stop the read after the first messages
     * needed. Without message id bounds the span is every partition, so the rows aren't read and the timestamps are
     * open.
     */
    private List<ClprMessage> getChannelMessages(byte[] channelId, Bounds messageIds, Direction order, int limit) {
        final long lower = messageIds.lower();
        final long upper = messageIds.upper();
        final var timestamps = getChannelTimestampBounds(channelId, messageIds);
        if (timestamps == null) {
            return List.of();
        }

        return order.isAscending()
                ? messageRepository.findByChannelIdAsc(
                        channelId, lower, upper, timestamps.lower(), timestamps.upper(), limit)
                : messageRepository.findByChannelIdDesc(
                        channelId, lower, upper, timestamps.lower(), timestamps.upper(), limit);
    }

    /** The timestamp span of the channel's rows overlapping the message ids, or null if there are none. */
    private @Nullable Bounds getChannelTimestampBounds(byte[] channelId, Bounds messageIds) {
        if (messageIds.lower() == 0L && messageIds.upper() == Long.MAX_VALUE) {
            return ALL_TIMESTAMPS;
        }

        final var lookups = messageLookupRepository.findLookups(
                channelId, ClprMessageLookup.NO_CONNECTOR_ID, messageIds.lower(), messageIds.upper());
        return lookups.isEmpty() ? null : getTimestampBounds(lookups);
    }

    /**
     * Reads a connector's messages within the message id bounds, an equal id being the bounds of just that id. A message
     * id has no partition key, so the connector's rows in {@code clpr_message_lookup}, which only exist for partitions
     * the connector has messages in, are read once in the requested order, and the messages are queried within the
     * consensus timestamp span of the rows needed to cover the limit. A connector's message ids are sparse within its
     * channel's, so rows are selected by their message counts, not by id widths. The importer is relied on to keep a row
     * for every partition the connector has messages in, with an accurate count, so the rows selected hold at least
     * the limit of messages.
     */
    private List<ClprMessage> getConnectorMessages(
            byte[] channelId, byte[] connectorId, Bounds messageIds, Direction order, int limit) {
        final boolean ascending = order.isAscending();
        final long lower = messageIds.lower();
        final long upper = messageIds.upper();

        // A row has at least one message, and at most one row at the start of the bounds is cut by them and isn't
        // counted, so a couple more rows than the limit are enough to cover it
        final int rowLimit = limit + 2;
        final var lookups = ascending
                ? messageLookupRepository.findLookupsAsc(channelId, connectorId, lower, upper, rowLimit)
                : messageLookupRepository.findLookupsDesc(channelId, connectorId, lower, upper, rowLimit);
        if (lookups.isEmpty()) {
            return List.of();
        }

        final var selected = selectLookups(lookups, lower, upper, limit);
        final var timestamps = getTimestampBounds(selected);

        return ascending
                ? messageRepository.findByChannelIdAndConnectorIdAsc(
                        channelId, connectorId, lower, upper, timestamps.lower(), timestamps.upper(), limit)
                : messageRepository.findByChannelIdAndConnectorIdDesc(
                        channelId, connectorId, lower, upper, timestamps.lower(), timestamps.upper(), limit);
    }

    /**
     * Message ids are assigned in sequence per channel, so a next link continues from the last message id returned. An
     * equal id is the range of just that id. Not equal isn't supported.
     */
    private Bounds getMessageIdBounds(Bound messageId) {
        messageId.verifyUnsupported(RangeOperator.NE);
        messageId.verifyEqualOrRange();
        messageId.verifySingleOccurrence();

        final long lowerBound = messageId.getAdjustedLowerRangeValue();
        final long upperBound =
                messageId.getCardinality(RangeOperator.EQ) > 0 ? lowerBound : messageId.adjustUpperBound();
        if (lowerBound > upperBound) {
            throw new IllegalArgumentException("Invalid range provided for message.id");
        }

        return new Bounds(lowerBound, upperBound);
    }

    /** The consensus timestamp span of the rows, the upper bound is exclusive. */
    private static Bounds getTimestampBounds(List<ClprMessageLookup> lookups) {
        final long lower = lookups.stream()
                .mapToLong(lookup -> lookup.getTimestampRange().lowerEndpoint())
                .min()
                .orElseThrow();
        final long upper = lookups.stream()
                .mapToLong(lookup -> lookup.getTimestampRange().upperEndpoint())
                .max()
                .orElseThrow();
        return new Bounds(lower, upper);
    }

    /** Takes the rows, in order, until the counts of the ones entirely inside the bounds cover the limit. */
    private static List<ClprMessageLookup> selectLookups(
            List<ClprMessageLookup> lookups, long lower, long upper, int limit) {
        final var selected = new ArrayList<ClprMessageLookup>();
        long count = 0;

        for (final var lookup : lookups) {
            selected.add(lookup);
            if (lookup.getFirstMessageId() >= lower && lookup.getLastMessageId() <= upper) {
                count += lookup.getMessageCount();
            }

            if (count >= limit) {
                break;
            }
        }

        return selected;
    }

    private record Bounds(long lower, long upper) {}
}

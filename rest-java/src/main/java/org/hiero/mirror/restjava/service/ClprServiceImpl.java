// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.valueOf;

import jakarta.inject.Named;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.restjava.RestJavaProperties;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesResult;
import org.hiero.mirror.restjava.parameter.ClprId;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprMessageRepository;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort.Direction;

@Named
@RequiredArgsConstructor
final class ClprServiceImpl implements ClprService {

    private final ClprChannelRepository channelRepository;
    private final ClprMessageRepository messageRepository;
    private final RestJavaProperties properties;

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
    public ClprMessagesResult getMessages(ClprMessagesRequest request) {
        final var timestamp = request.getTimestamp();
        final var bounds = getBounds(timestamp);

        // A message id without a timestamp is a lookup by id, so the default timestamp range doesn't apply
        if (timestamp.isEmpty() && !request.getMessageId().isEmpty()) {
            return new ClprMessagesResult(findMessagesById(request), null);
        }

        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final boolean lowerOpen = timestamp.getLower() == null;
        final var order = request.getOrder();

        // An open upper bound is now. An open lower bound is where the history starts, so ascending begins there and
        // is crawled forward by the next links, and descending is crawled back from the upper bound.
        long lower = bounds.lower();
        long upper = timestamp.getUpper() == null ? DomainUtils.now() : bounds.upper();
        if (lowerOpen && order == Direction.ASC) {
            final var start = getStartTimestamp(request);
            if (start.isEmpty()) {
                return new ClprMessagesResult(List.of(), null);
            }

            lower = start.get();
        }

        if (lower > upper) {
            return new ClprMessagesResult(List.of(), null);
        }

        // Messages are partitioned by timestamp, so a range wider than the maximum is truncated to limit the
        // partitions scanned. Descending keeps the newest part and ascending keeps the oldest part, and the result
        // says where to continue from so the client can reach the rest.
        if (upper - lower <= maxRange) {
            return new ClprMessagesResult(findMessages(request, new TimestampBounds(lower, upper)), null);
        }

        final long resume;
        if (order == Direction.ASC) {
            upper = lower + maxRange;
            resume = upper;
        } else {
            lower = upper - maxRange;
            resume = lower;
        }

        final var messages = findMessages(request, new TimestampBounds(lower, upper));
        if (!lowerOpen || order == Direction.ASC) {
            return new ClprMessagesResult(messages, resume);
        }

        return new ClprMessagesResult(messages, getDescendingResumeTimestamp(request, messages, resume));
    }

    /** Looks messages up by message id alone, with no timestamp range. */
    private List<ClprMessageDto> findMessagesById(ClprMessagesRequest request) {
        final var channelId = request.getChannelId().bytes();
        final var connectorId = toBytes(request.getConnectorId());
        final var messageId = getMessageIdBounds(request.getMessageId());

        return connectorId != null
                ? messageRepository.findByChannelIdAndConnectorIdAndMessageIdBetween(
                        channelId,
                        connectorId,
                        messageId.lower(),
                        messageId.upper(),
                        request.getOrder(),
                        request.getLimit())
                : messageRepository.findByChannelIdAndMessageIdBetween(
                        channelId, messageId.lower(), messageId.upper(), request.getOrder(), request.getLimit());
    }

    private List<ClprMessageDto> findMessages(ClprMessagesRequest request, TimestampBounds bounds) {
        final var channelId = request.getChannelId().bytes();
        final var connectorId = toBytes(request.getConnectorId());

        final var messageId = getMessageIdBounds(request.getMessageId());

        return connectorId != null
                ? messageRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId,
                        connectorId,
                        bounds.lower(),
                        bounds.upper(),
                        messageId.lower(),
                        messageId.upper(),
                        request.getOrder(),
                        request.getLimit())
                : messageRepository.findByChannelIdAndTimestampBetween(
                        channelId,
                        bounds.lower(),
                        bounds.upper(),
                        messageId.lower(),
                        messageId.upper(),
                        request.getOrder(),
                        request.getLimit());
    }

    /**
     * Without a lower bound, a descending window continues back to where the history starts, which is the channel's
     * creation, or the connector's when filtering by connector since it's later. The messages found say where, and
     * an empty window can't, so it's looked up.
     */
    @Nullable
    private Long getDescendingResumeTimestamp(ClprMessagesRequest request, List<ClprMessageDto> messages, long resume) {
        final var start = messages.isEmpty()
                ? getStartTimestamp(request)
                : Optional.of(messages.getFirst().startTimestamp());
        if (start.isEmpty() || resume <= start.get()) {
            return null;
        }

        return resume;
    }

    /**
     * Messages of one bundle share a timestamp, so the message id is the tie breaker a next link continues from. An
     * equal id is the range of just that id, and since ids increase with the timestamp a range narrows the page like
     * a timestamp does. Not equal isn't supported.
     */
    private TimestampBounds getMessageIdBounds(Bound messageId) {
        messageId.verifyUnsupported(RangeOperator.NE);
        messageId.verifyEqualOrRange();
        messageId.verifySingleOccurrence();

        final long lowerBound = messageId.getAdjustedLowerRangeValue();
        final long upperBound =
                messageId.getCardinality(RangeOperator.EQ) > 0 ? lowerBound : messageId.adjustUpperBound();
        if (lowerBound > upperBound) {
            throw new IllegalArgumentException("Invalid range provided for message.id");
        }

        return new TimestampBounds(lowerBound, upperBound);
    }

    /** Validates the timestamp and returns its inclusive bounds. */
    private TimestampBounds getBounds(Bound timestamp) {
        timestamp.verifyUnsupported(RangeOperator.NE);
        timestamp.verifySingleOccurrence();

        final long lowerBound = timestamp.getAdjustedLowerRangeValue();
        final long upperBound = timestamp.adjustUpperBound();
        if (lowerBound > upperBound) {
            throw new IllegalArgumentException("Invalid range provided for timestamp");
        }

        return new TimestampBounds(lowerBound, upperBound);
    }

    private Optional<Long> getStartTimestamp(ClprMessagesRequest request) {
        return messageRepository.findStartTimestamp(request.getChannelId().bytes(), toBytes(request.getConnectorId()));
    }

    private static byte @Nullable [] toBytes(@Nullable ClprId id) {
        return id != null ? id.bytes() : null;
    }

    private record TimestampBounds(long lower, long upper) {}
}

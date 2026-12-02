// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.valueOf;

import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import jakarta.inject.Named;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.rest.model.ClprMessageType;
import org.hiero.mirror.restjava.RestJavaProperties;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelDto;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesResult;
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
    public List<ClprChannelDto> getChannels(ClprChannelsRequest request) {
        final var channelId = request.getChannelId();
        final var status = request.getStatus();
        if (channelId != null && status == ClprChannelStatus.PENDING) {
            throw new IllegalArgumentException("channel.id can't be combined with status PENDING");
        }

        final var bounds = getBounds(request.getTimestamp());
        final Integer statusNumber = status != null ? valueOf(status.name()).getNumber() : null;

        // Without a timestamp the bounds are open, so this is the channel's current state
        if (channelId != null) {
            return channelRepository.findByChannelIdAndTimestampBetween(
                    channelId, bounds.lower(), bounds.upper(), statusNumber);
        }

        return channelRepository.findAllByCreatedTimestampBetween(
                bounds.lower(), bounds.upper(), statusNumber, request.getOrder(), request.getLimit());
    }

    @Override
    public ClprMessagesResult getMessages(ClprMessagesRequest request) {
        final var timestamp = request.getTimestamp();
        final var bounds = getBounds(timestamp);
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        final boolean lowerOpen = timestamp.getLower() == null;
        final var order = request.getOrder();

        // An open upper bound is now. An open lower bound is the maximum range before the upper bound when ascending,
        // so the default window is the latest one, and when descending it's left open and truncated below.
        long lower = bounds.lower();
        long upper = timestamp.getUpper() == null ? DomainUtils.now() : bounds.upper();
        if (lowerOpen && order == Direction.ASC) {
            lower = Math.max(0L, upper - maxRange);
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
        if (lowerOpen) {
            return new ClprMessagesResult(messages, getResumeTimestamp(messages, resume));
        }

        return new ClprMessagesResult(messages, resume);
    }

    private List<ClprMessageDto> findMessages(ClprMessagesRequest request, TimestampBounds bounds) {
        final var channelId = request.getChannelId();
        final var connectorId = request.getConnectorId();
        final var type = request.getType();
        final var typeNumber = type != null ? getPayloadNumber(type) : null;

        final var messageId = getMessageIdBounds(request.getMessageId());

        return connectorId != null
                ? messageRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                        channelId,
                        connectorId,
                        bounds.lower(),
                        bounds.upper(),
                        messageId.lower(),
                        messageId.upper(),
                        typeNumber,
                        request.getOrder(),
                        request.getLimit())
                : messageRepository.findByChannelIdAndTimestampBetween(
                        channelId,
                        bounds.lower(),
                        bounds.upper(),
                        messageId.lower(),
                        messageId.upper(),
                        typeNumber,
                        request.getOrder(),
                        request.getLimit());
    }

    /**
     * Messages of one bundle share a timestamp, so the message id is the tie breaker a next link continues from. Only
     * ranges are supported, and since ids increase with the timestamp the range narrows the page like a timestamp does.
     */
    private TimestampBounds getMessageIdBounds(Bound messageId) {
        messageId.verifyUnsupported(RangeOperator.EQ);
        messageId.verifyUnsupported(RangeOperator.NE);
        messageId.verifySingleOccurrence();

        final long lowerBound = messageId.getAdjustedLowerRangeValue();
        final long upperBound = messageId.adjustUpperBound();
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

    /** The stored message type is the payload's proto oneof field number. */
    private static int getPayloadNumber(ClprMessageType type) {
        return switch (type) {
            case CONTROL -> PayloadCase.CONTROL.getNumber();
            case DATA -> PayloadCase.MESSAGE.getNumber();
            case RESPONSE -> PayloadCase.MESSAGE_REPLY.getNumber();
        };
    }

    /**
     * Without a lower bound, the messages' start timestamp says where the history ends, which is the channel's
     * creation, or the connector's when filtering by connector since it's later. A window starting at or before it has
     * nothing older. An empty window can't say, so it has no continuation.
     */
    @Nullable
    private static Long getResumeTimestamp(List<ClprMessageDto> messages, long resume) {
        if (messages.isEmpty() || resume <= messages.getFirst().startTimestamp()) {
            return null;
        }

        return resume;
    }

    private record TimestampBounds(long lower, long upper) {}
}

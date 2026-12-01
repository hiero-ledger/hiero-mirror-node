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
        long lower = bounds.lower();
        long upper = bounds.upper();

        // An open side is bound by the channel's history, so an unknown channel has no messages
        if (!timestamp.hasLowerAndUpper()) {
            final var channels = channelRepository.findByChannelIdAndTimestampBetween(
                    request.getChannelId(), 0L, Long.MAX_VALUE, null);
            if (channels.isEmpty()) {
                return new ClprMessagesResult(List.of(), null);
            }

            lower = Math.max(lower, channels.getFirst().createdTimestamp());
            upper = Math.min(upper, DomainUtils.now());
            if (lower > upper) {
                return new ClprMessagesResult(List.of(), null);
            }
        }

        return getBoundedMessages(request, lower, upper);
    }

    /**
     * Messages are partitioned by timestamp, so a range wider than the maximum is truncated to limit the partitions
     * scanned. Descending keeps the newest part and ascending keeps the oldest part, and the result says where to
     * continue from so the client can reach the rest.
     */
    private ClprMessagesResult getBoundedMessages(ClprMessagesRequest request, long lower, long upper) {
        final long maxRange = properties.getMaxClprMessagesTimestampRange().toNanos();
        if (upper - lower <= maxRange) {
            return new ClprMessagesResult(findMessages(request, new TimestampBounds(lower, upper)), null);
        }

        final long resume;
        if (request.getOrder() == Direction.ASC) {
            upper = lower + maxRange;
            resume = upper;
        } else {
            lower = upper - maxRange;
            resume = lower;
        }

        return new ClprMessagesResult(findMessages(request, new TimestampBounds(lower, upper)), resume);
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

    private record TimestampBounds(long lower, long upper) {}
}

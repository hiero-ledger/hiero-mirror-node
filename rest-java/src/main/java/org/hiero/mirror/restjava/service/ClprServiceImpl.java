// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.valueOf;

import jakarta.inject.Named;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.parameter.ClprId;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprMessageRepository;
import org.jspecify.annotations.Nullable;

@Named
@RequiredArgsConstructor
final class ClprServiceImpl implements ClprService {

    private final ClprChannelRepository channelRepository;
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
    public List<ClprMessageDto> getMessages(ClprMessagesRequest request) {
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

    private static byte @Nullable [] toBytes(@Nullable ClprId id) {
        return id != null ? id.bytes() : null;
    }

    private record Bounds(long lower, long upper) {}
}

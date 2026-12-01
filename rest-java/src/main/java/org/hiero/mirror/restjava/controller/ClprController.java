// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.controller;

import static org.hiero.mirror.restjava.common.Constants.APPLICATION_JSON;
import static org.hiero.mirror.restjava.common.Constants.CHANNEL_ID;
import static org.hiero.mirror.restjava.common.Constants.CONNECTOR_ID;
import static org.hiero.mirror.restjava.common.Constants.DEFAULT_LIMIT;
import static org.hiero.mirror.restjava.common.Constants.MAX_LIMIT;
import static org.hiero.mirror.restjava.common.Constants.MESSAGE_ID;
import static org.hiero.mirror.restjava.common.Constants.STATUS;
import static org.hiero.mirror.restjava.common.Constants.TIMESTAMP;
import static org.hiero.mirror.restjava.common.Constants.TYPE;

import com.google.common.collect.ImmutableSortedMap;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.rest.model.ClprChannelsResponse;
import org.hiero.mirror.rest.model.ClprMessage;
import org.hiero.mirror.rest.model.ClprMessageType;
import org.hiero.mirror.rest.model.ClprMessagesResponse;
import org.hiero.mirror.rest.model.Links;
import org.hiero.mirror.restjava.common.LinkFactory;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.mapper.ClprChannelMapper;
import org.hiero.mirror.restjava.mapper.ClprMessageMapper;
import org.hiero.mirror.restjava.parameter.ClprId;
import org.hiero.mirror.restjava.parameter.NumberRangeParameter;
import org.hiero.mirror.restjava.parameter.TimestampParameter;
import org.hiero.mirror.restjava.service.Bound;
import org.hiero.mirror.restjava.service.ClprService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@NullMarked
@RequestMapping(value = "/api/v1/clpr", produces = APPLICATION_JSON)
@RequiredArgsConstructor
@RestController
final class ClprController {

    private static final Function<ClprChannel, Map<String, String>> EXTRACTOR =
            channel -> ImmutableSortedMap.of(TIMESTAMP, channel.getCreatedTimestamp());
    private static final Function<ClprMessage, Map<String, String>> MESSAGE_EXTRACTOR =
            message -> ImmutableSortedMap.of(
                    MESSAGE_ID, String.valueOf(message.getMessageId()), TIMESTAMP, message.getTimestamp());

    private final ClprChannelMapper clprChannelMapper;
    private final ClprMessageMapper clprMessageMapper;
    private final ClprService clprService;
    private final LinkFactory linkFactory;

    @GetMapping("/channels")
    ResponseEntity<ClprChannelsResponse> getChannels(
            @RequestParam(name = CHANNEL_ID, required = false) @Nullable ClprId channelId,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Positive @Max(MAX_LIMIT) int limit,
            @RequestParam(defaultValue = "desc") Direction order,
            @RequestParam(name = STATUS, required = false) @Nullable ClprChannelStatus status,
            @RequestParam(name = TIMESTAMP, required = false, defaultValue = "") @Size(max = 2)
                    TimestampParameter[] timestamps) {
        final var request = ClprChannelsRequest.builder()
                .channelId(channelId != null ? channelId.bytes() : null)
                .limit(limit)
                .order(order)
                .status(status)
                .timestamp(getTimestampBound(channelId != null, timestamps))
                .build();

        final var channels = clprChannelMapper.map(clprService.getChannels(request));

        // A channel id returns at most one channel, so there is no next page
        final var links = request.getChannelId() != null
                ? new Links()
                : linkFactory.create(channels, PageRequest.of(0, limit, Sort.by(order, TIMESTAMP)), EXTRACTOR);

        final var response = new ClprChannelsResponse();
        response.setChannels(channels);
        response.setLinks(links);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/channels/{channelId}/messages")
    ResponseEntity<ClprMessagesResponse> getMessages(
            @PathVariable ClprId channelId,
            @RequestParam(name = CONNECTOR_ID, required = false) @Nullable ClprId connectorId,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Positive @Max(MAX_LIMIT) int limit,
            @RequestParam(name = MESSAGE_ID, required = false, defaultValue = "") @Size(max = 2)
                    NumberRangeParameter[] messageIds,
            @RequestParam(defaultValue = "desc") Direction order,
            @RequestParam(name = TIMESTAMP, required = false, defaultValue = "") @Size(max = 2)
                    TimestampParameter[] timestamps,
            @RequestParam(name = TYPE, required = false) @Nullable ClprMessageType type) {
        final var request = ClprMessagesRequest.builder()
                .channelId(channelId.bytes())
                .connectorId(connectorId != null ? connectorId.bytes() : null)
                .limit(limit)
                .messageId(new Bound(messageIds, false, MESSAGE_ID, null))
                .order(order)
                .timestamp(getTimestampBound(false, timestamps))
                .type(type)
                .build();

        final var result = clprService.getMessages(request);
        final var messages = clprMessageMapper.map(result.messages());
        final var page = PageRequest.of(0, limit, Sort.by(order, TIMESTAMP, MESSAGE_ID));
        final var resumeTimestamp = result.resumeTimestamp();

        // A full page links on from its last message. A short page of a default window may still have messages past
        // the window, so link on from the window's edge, which the link factory builds from a single boundary value.
        final var links = messages.size() < limit && resumeTimestamp != null
                ? linkFactory.create(
                        List.of(resumeTimestamp),
                        PageRequest.of(0, 1, Sort.by(order, TIMESTAMP)),
                        timestamp -> ImmutableSortedMap.of(TIMESTAMP, DomainUtils.toTimestamp(timestamp)))
                : linkFactory.create(messages, page, MESSAGE_EXTRACTOR);

        final var response = new ClprMessagesResponse();
        response.setLinks(links);
        response.setMessages(messages);
        return ResponseEntity.ok(response);
    }

    /**
     * With a channel id, timestamp is an "as of" time, so eq: is converted to lte:. Otherwise it filters a list, such as
     * the channels by created timestamp or a channel's messages by consensus timestamp, so eq: stays an exact match.
     */
    private static Bound getTimestampBound(boolean hasChannelId, TimestampParameter[] timestamps) {
        if (hasChannelId) {
            return Bound.of(timestamps, TIMESTAMP, null);
        }

        final var bound = new Bound(timestamps, false, TIMESTAMP, null);
        bound.adjustUpperRange();
        return bound;
    }
}

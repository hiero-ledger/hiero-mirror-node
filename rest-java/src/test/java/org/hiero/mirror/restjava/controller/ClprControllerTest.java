// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprMessagePayload.PayloadCase;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.hiero.mirror.common.domain.clpr.ClprChannelHistory;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelsResponse;
import org.hiero.mirror.rest.model.ClprMessagesResponse;
import org.hiero.mirror.restjava.dto.ClprMessageDto;
import org.hiero.mirror.restjava.mapper.ClprChannelMapper;
import org.hiero.mirror.restjava.mapper.ClprMessageMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient.RequestHeadersSpec;
import org.springframework.web.client.RestClient.RequestHeadersUriSpec;

@RequiredArgsConstructor
final class ClprControllerTest extends ControllerTest {

    private final ClprChannelMapper channelMapper;
    private final ClprMessageMapper messageMapper;

    private long lastMessageId;

    @DisplayName("/api/v1/clpr/channels")
    @Nested
    final class ChannelsEndpointTest extends EndpointTest {

        @Override
        protected String getUrl() {
            return "clpr/channels";
        }

        @Override
        protected RequestHeadersSpec<?> defaultRequest(RequestHeadersUriSpec<?> uriSpec) {
            persistChannel(100L, ClprChannelStatus.ACTIVE);
            return uriSpec.uri("");
        }

        @Test
        void list() {
            // given
            final var channel1 = persistChannel(100L, ClprChannelStatus.ACTIVE);
            final var channel2 = persistChannel(200L, ClprChannelStatus.PAUSED);

            // when
            final var actual = restClient.get().uri("").retrieve().toEntity(ClprChannelsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getChannels()).isEqualTo(expected(channel2, channel1));
                assertThat(response.getLinks().getNext()).isNull();
            });
            assertThat(actual.getHeaders().containsHeader(HttpHeaders.LINK)).isFalse();
            // Based on application.yml response headers configuration
            assertThat(actual.getHeaders().getCacheControl()).isEqualTo("public, max-age=5");
        }

        @Test
        void empty() {
            // when
            final var actual = restClient.get().uri("").retrieve().body(ClprChannelsResponse.class);

            // then
            assertThat(actual)
                    .isNotNull()
                    .satisfies(response -> assertThat(response.getChannels()).isEmpty());
        }

        @Test
        void orderAndStatus() {
            // given
            final var active1 = persistChannel(100L, ClprChannelStatus.ACTIVE);
            persistChannel(200L, ClprChannelStatus.PAUSED);
            final var active2 = persistChannel(300L, ClprChannelStatus.ACTIVE);

            // when
            final var actual =
                    restClient.get().uri("?status=ACTIVE&order=asc").retrieve().body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEqualTo(expected(active1, active2));
        }

        @ParameterizedTest
        @ValueSource(strings = {"status=active", "status=ACTIVE"})
        void statusWithoutOperatorIsCaseInsensitive(String query) {
            // given
            final var channel = persistChannel(100L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient.get().uri("?" + query).retrieve().body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEqualTo(expected(channel));
        }

        @Test
        void timestampBounds() {
            // given
            persistChannel(100L, ClprChannelStatus.ACTIVE);
            final var inRange = persistChannel(200L, ClprChannelStatus.ACTIVE);
            persistChannel(300L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0.000000200&timestamp=lt:0.000000300")
                    .retrieve()
                    .body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEqualTo(expected(inRange));
        }

        @ParameterizedTest
        @ValueSource(strings = {"?timestamp=eq:0.000000200", "?timestamp=0.000000200"})
        void timestampEqWithoutChannelIdIsExactMatch(String query) {
            // given
            persistChannel(100L, ClprChannelStatus.ACTIVE);
            final var exact = persistChannel(200L, ClprChannelStatus.ACTIVE);
            persistChannel(300L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient.get().uri(query).retrieve().body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEqualTo(expected(exact));
            assertThat(actual.getLinks().getNext()).isNull();
        }

        @Test
        void limitAndNextLink() {
            // given
            persistChannel(100L, ClprChannelStatus.ACTIVE);
            final var channel2 = persistChannel(200L, ClprChannelStatus.ACTIVE);
            final var channel3 = persistChannel(300L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient.get().uri("?limit=2").retrieve().toEntity(ClprChannelsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getChannels()).isEqualTo(expected(channel3, channel2));
                assertThat(response.getLinks().getNext())
                        .isEqualTo("/api/v1/clpr/channels?limit=2&timestamp=lt:0.000000200");
            });
            assertThat(actual.getHeaders().containsHeader(HttpHeaders.LINK)).isTrue();
        }

        @Test
        void byChannelId() {
            // given
            final var channel = persistChannel(100L, ClprChannelStatus.ACTIVE);
            persistChannel(200L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient
                    .get()
                    .uri("?channel.id={id}", hex(channel.getChannelId()))
                    .retrieve()
                    .toEntity(ClprChannelsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getChannels()).isEqualTo(expected(channel));
                assertThat(response.getLinks().getNext()).isNull();
            });
        }

        @Test
        void byChannelIdWithoutOperator() {
            // given
            final var channel = persistChannel(100L, ClprChannelStatus.ACTIVE);

            // when
            final var actual = restClient
                    .get()
                    .uri("?channel.id={id}", hex(channel.getChannelId()))
                    .retrieve()
                    .body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEqualTo(expected(channel));
        }

        @Test
        void byChannelIdNotFound() {
            // when
            final var actual = restClient
                    .get()
                    .uri("?channel.id={id}", hex(domainBuilder.bytes(32)))
                    .retrieve()
                    .body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).isEmpty();
        }

        @Test
        void byChannelIdAsOfTimestamp() {
            // given
            final var channelId = domainBuilder.bytes(32);
            final var history = persistHistory(channelId, ClprChannelStatus.ACTIVE, Range.closedOpen(100L, 200L));
            persistChannel(channelId, 100L, ClprChannelStatus.PAUSED, Range.atLeast(200L));

            // when
            final var actual = restClient
                    .get()
                    .uri("?channel.id={id}&timestamp=eq:0.000000150", hex(channelId))
                    .retrieve()
                    .body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels()).singleElement().satisfies(channel -> {
                assertThat(channel.getChannelId()).isEqualTo(hex(history.getChannelId()));
                assertThat(channel.getStatus().getValue()).isEqualTo("ACTIVE");
                assertThat(channel.getTimestamp().getTo()).isEqualTo("0.000000200");
            });
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "channel.id=0x1234",
                    "channel.id=eq:0x1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809",
                    "channel.id=gt:0x1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809",
                    "status=UNKNOWN",
                    "status=eq:ACTIVE",
                    "status=ne:ACTIVE",
                    "limit=0",
                    "limit=101",
                    "order=up",
                    "timestamp=ne:1",
                    "timestamp=abc",
                    "timestamp=gt:1&timestamp=gt:2",
                    "timestamp=gte:2&timestamp=lte:1",
                    "timestamp=1&timestamp=2&timestamp=3",
                })
        void invalidParameters(String query) {
            // when
            final var callable = (ThrowingCallable)
                    () -> restClient.get().uri("?" + query).retrieve().toBodilessEntity();

            // then
            assertThatThrownBy(callable).isInstanceOf(HttpClientErrorException.BadRequest.class);
        }
    }

    @DisplayName("/api/v1/clpr/channels/{channelId}/messages")
    @Nested
    final class MessagesEndpointTest extends EndpointTest {

        private static final String RANGE = "timestamp=gte:0&timestamp=lte:1";

        private byte[] channelId;

        @Override
        protected String getUrl() {
            return "clpr/channels";
        }

        @Override
        protected RequestHeadersSpec<?> defaultRequest(RequestHeadersUriSpec<?> uriSpec) {
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            return uriSpec.uri("/{id}/messages?timestamp=gte:0&timestamp=lte:1", hex(channelId));
        }

        @Test
        void list() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var message1 = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var message2 = persistMessage(channelId, 200L, PayloadCase.MESSAGE_REPLY.getNumber());
            persistMessage(domainBuilder.bytes(32), 150L, PayloadCase.MESSAGE.getNumber()); // another channel

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1");

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getMessages()).isEqualTo(messageMapper.map(asData(message2, message1)));
                assertThat(response.getLinks().getNext()).isNull();
            });
            assertThat(actual.getHeaders().getCacheControl()).isNotBlank();
        }

        @Test
        void empty() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1");

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getMessages()).isEmpty();
                assertThat(response.getLinks().getNext()).isNull();
            });
        }

        @Test
        void acknowledged() {
            // given
            channelId = domainBuilder.bytes(32);
            domainBuilder
                    .clprChannel()
                    .customize(c -> c.ackedMessageId(1L)
                            .channelId(channelId)
                            .createdTimestamp(1L)
                            .nextMessageId(3L)
                            .status(ClprChannelStatus.ACTIVE.getNumber())
                            .timestampRange(Range.atLeast(1L)))
                    .persist();
            persistMessage(channelId, 100L, 1L, PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, 200L, 2L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&order=asc");

            // then
            assertThat(actual.getBody().getMessages())
                    .extracting(m -> m.getAcknowledged())
                    .containsExactly(true, false);
        }

        @Test
        void orderAndTimestamp() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var data = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var response = persistResponse(channelId, 300L);
            persistMessage(channelId, 400L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gt:0.000000100&timestamp=lt:0.000000400");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(response, data)));
        }

        @Test
        void listReturnsAllTypesInOrder() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var data = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var response = persistResponse(channelId, 200L);
            final var control = persistControl(channelId, 300L);

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&order=asc");

            // then
            assertThat(actual.getBody().getMessages())
                    .isEqualTo(messageMapper.map(asData(data, response, control)))
                    .extracting(m -> m.getType().getValue())
                    .containsExactly("DATA", "RESPONSE", "CONTROL");
            assertThat(actual.getBody().getMessages().get(1)).satisfies(message -> {
                assertThat(message.getConnectorId()).isNull();
                assertThat(message.getMessageData()).isNull();
                assertThat(message.getReplyStatus().getValue()).isEqualTo("SUCCESS");
                assertThat(message.getReplyToMessageId()).isEqualTo(7L);
                assertThat(message.getSender()).isNull();
                assertThat(message.getTargetApplication()).isNull();
            });
            assertThat(actual.getBody().getMessages().get(2)).satisfies(message -> {
                assertThat(message.getConnectorId()).isNull();
                assertThat(message.getMessageData()).isNull();
                assertThat(message.getReplyStatus()).isNull();
                assertThat(message.getReplyToMessageId()).isNull();
                assertThat(message.getSender()).isNull();
                assertThat(message.getTargetApplication()).isNull();
            });
        }

        @Test
        void byConnectorIdExcludesResponseAndControl() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var data = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            persistResponse(channelId, 200L);
            persistControl(channelId, 300L);

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&connector.id=" + hex(data.getConnectorId()));

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(data)));
        }

        @Test
        void timestampEqIsExactMatch() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var exact = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, 300L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=eq:0.000000200");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(exact)));
        }

        @Test
        void messagesSharingTimestampArePagedByMessageId() {
            // given: three messages of one bundle share a timestamp
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var third = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());

            // when
            final var page1 = get("timestamp=gte:0&timestamp=lte:1&limit=1");

            // then: the next link continues from the last message, and no message is skipped or repeated
            assertThat(page1.getBody().getMessages()).isEqualTo(messageMapper.map(asData(third)));
            assertThat(page1.getBody().getLinks().getNext())
                    .endsWith("/messages?timestamp=gte:0&timestamp=lte:0.000000200&limit=1&message.id=lt:"
                            + third.getMessageId());
            final var page2 = follow(page1);
            assertThat(page2.getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
            final var page3 = follow(page2);
            assertThat(page3.getBody().getMessages()).isEqualTo(messageMapper.map(asData(first)));
            assertThat(follow(page3).getBody().getMessages()).isEmpty();
        }

        @Test
        void messagesSharingTimestampArePagedAscending() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());

            // when
            final var page1 = get("timestamp=gte:0&timestamp=lte:1&limit=1&order=asc");

            // then
            assertThat(page1.getBody().getMessages()).isEqualTo(messageMapper.map(asData(first)));
            assertThat(page1.getBody().getLinks().getNext())
                    .contains("timestamp=gte:0.000000200")
                    .contains("message.id=gt:" + first.getMessageId());
            assertThat(follow(page1).getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
        }

        @Test
        void singleTimestampRangeLinksOnByMessageId() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 100_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, 100_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var page1 = get("timestamp=gte:100.000000000&timestamp=lte:100.000000000&limit=1");

            // then: the link keeps the range and adds the message id, instead of an empty exclusive timestamp range
            assertThat(page1.getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
            assertThat(page1.getBody().getLinks().getNext())
                    .endsWith("/messages?timestamp=gte:100.000000000&timestamp=lte:100.000000000&limit=1&message.id=lt:"
                            + second.getMessageId());
            assertThat(follow(page1).getBody().getMessages()).isEqualTo(messageMapper.map(asData(first)));
        }

        @Test
        void timestampEqualLinksOnByMessageId() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 100_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, 100_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var page1 = get("timestamp=eq:100.000000000&limit=1");

            // then
            assertThat(page1.getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
            assertThat(page1.getBody().getLinks().getNext())
                    .endsWith("/messages?timestamp=eq:100.000000000&limit=1&message.id=lt:" + second.getMessageId());
            assertThat(follow(page1).getBody().getMessages()).isEqualTo(messageMapper.map(asData(first)));
        }

        @Test
        void messageIdWithoutTimestampIgnoresDefaultRange() {
            // given: the messages are older than the default range
            final long now = DomainUtils.now();
            channelId = persistChannel(now - Duration.ofDays(100).toNanos(), ClprChannelStatus.ACTIVE)
                    .getChannelId();
            persistMessage(channelId, now - Duration.ofDays(90).toNanos(), PayloadCase.MESSAGE.getNumber());
            final var second =
                    persistMessage(channelId, now - Duration.ofDays(80).toNanos(), PayloadCase.MESSAGE.getNumber());
            final var third =
                    persistMessage(channelId, now - Duration.ofDays(70).toNanos(), PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("message.id=gte:%d".formatted(second.getMessageId()));

            // then: there's no truncation, so nothing links on to an older range
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(third, second)));
            assertThat(actual.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void messageIdEqual() {
            // given: the messages are older than the default range
            final long now = DomainUtils.now();
            channelId = persistChannel(now - Duration.ofDays(100).toNanos(), ClprChannelStatus.ACTIVE)
                    .getChannelId();
            persistMessage(channelId, now - Duration.ofDays(90).toNanos(), PayloadCase.MESSAGE.getNumber());
            final var second =
                    persistMessage(channelId, now - Duration.ofDays(80).toNanos(), PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, now - Duration.ofDays(70).toNanos(), PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("message.id=eq:%d".formatted(second.getMessageId()));

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
        }

        @Test
        void messageIdFilter() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&message.id=gte:%d&message.id=lte:%d"
                    .formatted(second.getMessageId(), second.getMessageId()));

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(second)));
        }

        @Test
        void explicitRangeOverMaximumIsTruncatedAndLinksOnToOlderMessages() {
            // given: a 60 day range, with one message in its newest 30 days and one before
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var older = persistMessage(channelId, 1_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var newer = persistMessage(channelId, 4_000_000_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:5184000");

            // then: only the newest 30 days are returned, and the short page still links on
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(newer)));
            assertThat(actual.getBody().getLinks().getNext())
                    .endsWith("/messages?timestamp=gte:0&timestamp=lt:2592000.000000000");

            // and the link returns the older message, which has nothing further
            final var next = restClient
                    .get()
                    .uri(actual.getBody().getLinks().getNext().replace("/api/v1/clpr/channels", ""))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
            assertThat(next.getBody().getMessages()).isEqualTo(messageMapper.map(asData(older)));
            assertThat(next.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void explicitAscendingRangeOverMaximumIsTruncatedAndLinksOnToNewerMessages() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var older = persistMessage(channelId, 1_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var newer = persistMessage(channelId, 4_000_000_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:5184000&order=asc");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(older)));
            assertThat(actual.getBody().getLinks().getNext())
                    .endsWith("/messages?timestamp=lte:5184000&timestamp=gt:2592000.000000000&order=asc");

            // and the link returns the newer message, which has nothing further
            final var next = restClient
                    .get()
                    .uri(actual.getBody().getLinks().getNext().replace("/api/v1/clpr/channels", ""))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
            assertThat(next.getBody().getMessages()).isEqualTo(messageMapper.map(asData(newer)));
            assertThat(next.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void defaultDescendingReturnsLatestWindowAndLinksOnToOlderMessages() {
            // given: the channel is older than the default window, and one message is before it
            final long created = DomainUtils.now() - Duration.ofDays(45).toNanos();
            channelId = persistChannel(created, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(
                    channelId, created + 1_000_000_000L, PayloadCase.MESSAGE.getNumber()); // before the default window
            final var recent =
                    persistMessage(channelId, DomainUtils.now() - 1_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("");

            // then: the short page still links on, to messages older than the window
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(recent)));
            assertThat(actual.getBody().getLinks().getNext())
                    .startsWith("/api/v1/clpr/channels/" + hex(channelId) + "/messages?timestamp=lt:");
            assertThat(actual.getHeaders().containsHeader(HttpHeaders.LINK)).isTrue();

            // and the link returns the older message, which has nothing further
            final var next = restClient
                    .get()
                    .uri(actual.getBody().getLinks().getNext().replace("/api/v1/clpr/channels", ""))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
            assertThat(next.getBody().getMessages()).hasSize(1);
            assertThat(next.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void defaultDescendingQuietPeriodLongerThanWindowStillLinksToOlderMessages() {
            // given: a channel 100 days old whose only message is 75 days old, so the latest windows are empty
            final long now = DomainUtils.now();
            channelId = persistChannel(now - Duration.ofDays(100).toNanos(), ClprChannelStatus.ACTIVE)
                    .getChannelId();
            final var message =
                    persistMessage(channelId, now - Duration.ofDays(75).toNanos(), PayloadCase.MESSAGE.getNumber());

            // when
            final var first = get("");

            // then: the empty first page still links on, so the client doesn't conclude there's no data
            assertThat(first.getBody().getMessages()).isEmpty();
            assertThat(first.getBody().getLinks().getNext())
                    .startsWith("/api/v1/clpr/channels/" + hex(channelId) + "/messages?timestamp=lt:");

            // and following the links reaches the message and then ends at the start of the history
            final var found = new ArrayList<>(first.getBody().getMessages());
            String next = first.getBody().getLinks().getNext();
            int pages = 1;
            while (next != null) {
                assertThat(++pages).isLessThanOrEqualTo(6);
                final var page = restClient
                        .get()
                        .uri(next.replace("/api/v1/clpr/channels", ""))
                        .retrieve()
                        .toEntity(ClprMessagesResponse.class);
                found.addAll(page.getBody().getMessages());
                next = page.getBody().getLinks().getNext();
            }

            assertThat(found).isEqualTo(messageMapper.map(asData(message)));
        }

        @Test
        void defaultDescendingWithChannelInsideWindowHasNoNextLink() {
            // given: the channel was created within the default window
            final long created = DomainUtils.now() - 2_000_000_000L;
            channelId = persistChannel(created, ClprChannelStatus.ACTIVE).getChannelId();
            final var message = persistMessage(channelId, created + 1_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(message)));
            assertThat(actual.getBody().getLinks().getNext()).isNull();
            assertThat(actual.getHeaders().containsHeader(HttpHeaders.LINK)).isFalse();
        }

        @Test
        void defaultAscendingStartsAtChannelCreationAndLinksOnToNewerMessages() {
            // given: the channel is older than the maximum range, with one message at its start and one now
            final long created = DomainUtils.now() - Duration.ofDays(45).toNanos();
            channelId = persistChannel(created, ClprChannelStatus.ACTIVE).getChannelId();
            final var oldest = persistMessage(channelId, created + 1_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var recent =
                    persistMessage(channelId, DomainUtils.now() - 1_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("order=asc");

            // then: the first window is the oldest, and the short page still links on to newer messages
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(oldest)));
            assertThat(actual.getBody().getLinks().getNext())
                    .startsWith("/api/v1/clpr/channels/" + hex(channelId) + "/messages?order=asc&timestamp=gt:");

            // and the link returns the newer message, which has nothing further
            final var next = restClient
                    .get()
                    .uri(actual.getBody().getLinks().getNext().replace("/api/v1/clpr/channels", ""))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
            assertThat(next.getBody().getMessages()).isEqualTo(messageMapper.map(asData(recent)));
            assertThat(next.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void defaultAscendingWithChannelInsideWindowHasNoNextLink() {
            // given: the channel was created within the maximum range
            final long created = DomainUtils.now() - 3_000_000_000L;
            channelId = persistChannel(created, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, created + 1_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var second = persistMessage(channelId, created + 2_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("order=asc");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(first, second)));
            assertThat(actual.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void defaultWithFullPageLinksFromLastMessage() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final long now = DomainUtils.now();
            persistMessage(channelId, now - 3_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var message2 = persistMessage(channelId, now - 2_000_000_000L, PayloadCase.MESSAGE.getNumber());
            final var message3 = persistMessage(channelId, now - 1_000_000_000L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("limit=2");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(message3, message2)));
            assertThat(actual.getBody().getLinks().getNext())
                    .isEqualTo("/api/v1/clpr/channels/" + hex(channelId) + "/messages?limit=2&timestamp=lte:"
                            + DomainUtils.toTimestamp(message2.getConsensusTimestamp()) + "&message.id=lt:"
                            + message2.getMessageId());
        }

        @Test
        void defaultUnknownChannel() {
            // given
            channelId = domainBuilder.bytes(32);

            // when
            final var actual = get("");

            // then
            assertThat(actual.getBody().getMessages()).isEmpty();
            assertThat(actual.getBody().getLinks().getNext()).isNull();
        }

        @Test
        void timestampRangeOfExactlyMaximumSucceeds() {
            // given: 30 days is 2592000 seconds, so the range is [0.000000100, 2592000.000000100]
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var last = persistMessage(channelId, 2_592_000_000_000_100L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0.000000100&timestamp=lte:2592000.000000100&order=asc");

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(first, last)));
        }

        @Test
        void timestampRangeOfExactlyMaximumWithConnectorId() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var first = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, 2_592_000_000_000_100L, PayloadCase.MESSAGE.getNumber()); // another connector

            // when
            final var actual = get("timestamp=gte:0.000000100&timestamp=lte:2592000.000000100&connector.id="
                    + hex(first.getConnectorId()));

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(first)));
        }

        @Test
        void byConnectorId() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            final var message = persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&connector.id=" + hex(message.getConnectorId()));

            // then
            assertThat(actual.getBody().getMessages()).isEqualTo(messageMapper.map(asData(message)));
        }

        @Test
        void limitAndNextLink() {
            // given
            channelId = persistChannel(100L, ClprChannelStatus.ACTIVE).getChannelId();
            persistMessage(channelId, 100L, PayloadCase.MESSAGE.getNumber());
            final var message2 = persistMessage(channelId, 200L, PayloadCase.MESSAGE.getNumber());
            final var message3 = persistMessage(channelId, 300L, PayloadCase.MESSAGE.getNumber());

            // when
            final var actual = get("timestamp=gte:0&timestamp=lte:1&limit=2");

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getMessages()).isEqualTo(messageMapper.map(asData(message3, message2)));
                assertThat(response.getLinks().getNext()).startsWith("/api/v1/clpr/channels/");
                assertThat(response.getLinks().getNext())
                        .endsWith("/messages?timestamp=gte:0&timestamp=lte:0.000000200&limit=2&message.id=lt:"
                                + message2.getMessageId());
            });
            assertThat(actual.getHeaders().containsHeader(HttpHeaders.LINK)).isTrue();
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "timestamp=gte:0&timestamp=lte:1&connector.id=0x1234",
                    "timestamp=gte:0&timestamp=lte:1&limit=0",
                    "timestamp=gte:0&timestamp=lte:1&limit=101",
                    "timestamp=gte:0&timestamp=lte:1&order=up",
                    "timestamp=gte:0&timestamp=lte:1&message.id=ne:5",
                    "timestamp=gte:0&timestamp=lte:1&message.id=eq:5&message.id=gt:1",
                    "timestamp=gte:0&timestamp=lte:1&message.id=gt:-1",
                    "timestamp=gte:0&timestamp=lte:1&message.id=gte:5&message.id=lt:5",
                    "timestamp=gte:0&timestamp=lte:1&connector.id=eq:0x"
                            + "abababababababababababababababababababababababababababababababab",
                    "timestamp=ne:1",
                    "timestamp=abc",
                    "timestamp=gt:1&timestamp=gt:2",
                    "timestamp=gte:2&timestamp=lte:1",
                    "timestamp=1&timestamp=2&timestamp=3",
                })
        void invalidParameters(String query) {
            // when
            final var callable = (ThrowingCallable) () -> restClient
                    .get()
                    .uri("/{id}/messages?" + query, hex(domainBuilder.bytes(32)))
                    .retrieve()
                    .toBodilessEntity();

            // then
            assertThatThrownBy(callable).isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {"0x1234", "eq:0x1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809"})
        void invalidChannelId(String id) {
            // when
            final var callable = (ThrowingCallable) () -> restClient
                    .get()
                    .uri("/{id}/messages?timestamp=gte:0&timestamp=lte:1", id)
                    .retrieve()
                    .toBodilessEntity();

            // then
            assertThatThrownBy(callable).isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        private ResponseEntity<ClprMessagesResponse> get(String query) {
            return restClient
                    .get()
                    .uri("/{id}/messages?" + query, hex(channelId))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
        }

        private ResponseEntity<ClprMessagesResponse> follow(ResponseEntity<ClprMessagesResponse> page) {
            final var next = page.getBody().getLinks().getNext();
            assertThat(next).isNotNull();
            return restClient
                    .get()
                    .uri(next.replace("/api/v1/clpr/channels", ""))
                    .retrieve()
                    .toEntity(ClprMessagesResponse.class);
        }
    }

    private static List<ClprMessageDto> asData(ClprMessage... messages) {
        return Arrays.stream(messages)
                .map(m -> ClprMessageDto.builder()
                        .channelId(m.getChannelId())
                        .connectorId(m.getConnectorId())
                        .consensusTimestamp(m.getConsensusTimestamp())
                        .messageData(m.getMessageData())
                        .messageId(m.getMessageId())
                        .messageType(m.getMessageType())
                        .replyStatus(m.getReplyStatus())
                        .replyToMessageId(m.getReplyToMessageId())
                        .runningHash(m.getRunningHash())
                        .sender(m.getSender())
                        .targetApplication(m.getTargetApplication())
                        .build())
                .toList();
    }

    private ClprMessage persistMessage(byte[] channelId, long timestamp, int type) {
        // Message ids increase with the timestamp, and tests persist messages in timestamp order
        return persistMessage(channelId, timestamp, ++lastMessageId, type);
    }

    private ClprMessage persistMessage(byte[] channelId, long timestamp, long messageId, int type) {
        final var message = domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .consensusTimestamp(timestamp)
                        .controlMessage(null)
                        .messageId(messageId)
                        .messageType(type))
                .persist();
        domainBuilder
                .clprConnector()
                .customize(c -> c.channelId(channelId)
                        .connectorId(message.getConnectorId())
                        .createdTimestamp(1L)
                        .timestampRange(Range.atLeast(1L)))
                .persist();
        return message;
    }

    /** A Response has no connector, sender or target application, but has a reply status and the replied-to id. */
    private ClprMessage persistResponse(byte[] channelId, long timestamp) {
        return domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(null)
                        .consensusTimestamp(timestamp)
                        .controlMessage(null)
                        .messageData(null)
                        .messageId(++lastMessageId)
                        .messageType(PayloadCase.MESSAGE_REPLY.getNumber())
                        .replyStatus(ClprMessageReplyStatus.SUCCESS_VALUE)
                        .replyToMessageId(7L)
                        .sender(null)
                        .targetApplication(null))
                .persist();
    }

    /** A Control message has no connector, sender, target application, payload or reply. */
    private ClprMessage persistControl(byte[] channelId, long timestamp) {
        return domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(channelId)
                        .connectorId(null)
                        .consensusTimestamp(timestamp)
                        .controlMessage(null)
                        .messageData(null)
                        .messageId(++lastMessageId)
                        .messageType(PayloadCase.CONTROL.getNumber())
                        .replyStatus(null)
                        .replyToMessageId(null)
                        .sender(null)
                        .targetApplication(null))
                .persist();
    }

    private static String hex(byte[] bytes) {
        return "0x" + HexFormat.of().formatHex(bytes);
    }

    private List<ClprChannel> expected(org.hiero.mirror.common.domain.clpr.ClprChannel... channels) {
        return channelMapper.map(List.of(channels));
    }

    private org.hiero.mirror.common.domain.clpr.ClprChannel persistChannel(
            long createdTimestamp, ClprChannelStatus status) {
        return persistChannel(domainBuilder.bytes(32), createdTimestamp, status, Range.atLeast(createdTimestamp));
    }

    private org.hiero.mirror.common.domain.clpr.ClprChannel persistChannel(
            byte[] channelId, long createdTimestamp, ClprChannelStatus status, Range<Long> timestampRange) {
        return domainBuilder
                .clprChannel()
                .customize(b -> b.channelId(channelId)
                        .createdTimestamp(createdTimestamp)
                        .status(status.getNumber())
                        .timestampRange(timestampRange))
                .persist();
    }

    private ClprChannelHistory persistHistory(byte[] channelId, ClprChannelStatus status, Range<Long> range) {
        return domainBuilder
                .clprChannelHistory()
                .customize(b -> b.channelId(channelId)
                        .createdTimestamp(100L)
                        .status(status.getNumber())
                        .timestampRange(range))
                .persist();
    }
}

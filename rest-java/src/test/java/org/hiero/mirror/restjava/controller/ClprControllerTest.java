// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import org.hiero.mirror.common.converter.ObjectToStringSerializer;
import org.hiero.mirror.common.domain.clpr.AbstractClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprChannelHistory;
import org.hiero.mirror.common.domain.clpr.ClprChannelPendingCommitment;
import org.hiero.mirror.common.domain.clpr.ClprPendingCommitmentStatus;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.hiero.mirror.rest.model.ClprChannelsResponse;
import org.hiero.mirror.rest.model.ClprEndpointManifest;
import org.hiero.mirror.rest.model.ClprLedgerConfiguration;
import org.hiero.mirror.restjava.dto.ClprChannelDto;
import org.hiero.mirror.restjava.mapper.ClprChannelMapper;
import org.hiero.mirror.restjava.mapper.ClprEndpointManifestMapper;
import org.hiero.mirror.restjava.mapper.ClprLedgerConfigurationMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient.RequestHeadersSpec;
import org.springframework.web.client.RestClient.RequestHeadersUriSpec;

@RequiredArgsConstructor
final class ClprControllerTest extends ControllerTest {

    private final ClprChannelMapper channelMapper;
    private final ClprEndpointManifestMapper endpointManifestMapper;
    private final ClprLedgerConfigurationMapper ledgerConfigurationMapper;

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
                assertThat(response.getChannels()).isEqualTo(channelMapper.map(asData(channel2, channel1)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(active1, active2)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(channel)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(inRange)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(exact)));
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
                assertThat(response.getChannels()).isEqualTo(channelMapper.map(asData(channel3, channel2)));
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
                assertThat(response.getChannels()).isEqualTo(channelMapper.map(asData(channel)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(channel)));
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
            assertThat(actual.getChannels()).isEqualTo(channelMapper.map(asData(history)));
        }

        @Test
        void pending() {
            // given
            persistChannel(100L, ClprChannelStatus.ACTIVE);
            persistPending(200L, ClprPendingCommitmentStatus.COMPLETED);
            final var open1 = persistPending(300L, ClprPendingCommitmentStatus.OPEN);
            final var open2 = persistPending(400L, ClprPendingCommitmentStatus.OPEN);

            // when
            final var actual =
                    restClient.get().uri("?status=PENDING").retrieve().body(ClprChannelsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getChannels())
                    .extracting(channel -> channel.getOwnershipCommitment())
                    .containsExactly(hex(open2.getOwnershipCommitment()), hex(open1.getOwnershipCommitment()));
            assertThat(actual.getChannels())
                    .allSatisfy(channel ->
                            assertThat(channel.getStatus().getValue()).isEqualTo("PENDING"));
        }

        @Test
        void pendingWithChannelId() {
            // when
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable) () -> restClient
                    .get()
                    .uri("?status=PENDING&channel.id={id}", hex(domainBuilder.bytes(32)))
                    .retrieve()
                    .toBodilessEntity();

            // then
            validateError(
                    callable,
                    HttpClientErrorException.BadRequest.class,
                    "channel.id can't be combined with status PENDING");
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
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable)
                    () -> restClient.get().uri("?" + query).retrieve().toBodilessEntity();

            // then
            org.assertj.core.api.Assertions.assertThatThrownBy(callable)
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }
    }

    @DisplayName("/api/v1/clpr/configuration")
    @Nested
    final class LedgerConfigurationEndpointTest extends EndpointTest {

        @Override
        protected String getUrl() {
            return "clpr/configuration";
        }

        @Override
        protected RequestHeadersSpec<?> defaultRequest(RequestHeadersUriSpec<?> uriSpec) {
            domainBuilder.clprLedgerConfiguration().persist();
            return uriSpec.uri("");
        }

        @Test
        void latest() {
            // given
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(c -> c.consensusTimestamp(100L))
                    .persist();
            final var latest = domainBuilder
                    .clprLedgerConfiguration()
                    .customize(c -> c.consensusTimestamp(200L))
                    .persist();

            // when
            final var actual = restClient.get().uri("").retrieve().body(ClprLedgerConfiguration.class);

            // then
            assertThat(actual).isEqualTo(ledgerConfigurationMapper.map(latest));
        }

        @Test
        void timestamp() {
            // given
            final var older = domainBuilder
                    .clprLedgerConfiguration()
                    .customize(c -> c.consensusTimestamp(100L))
                    .persist();
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(c -> c.consensusTimestamp(200L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=lte:0.000000150")
                    .retrieve()
                    .body(ClprLedgerConfiguration.class);

            // then
            assertThat(actual).isEqualTo(ledgerConfigurationMapper.map(older));
        }

        @Test
        void timestampBoundedWindowReturnsLatestInWindow() {
            // given
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(e -> e.consensusTimestamp(100L))
                    .persist();
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(e -> e.consensusTimestamp(200L))
                    .persist();
            final var inWindow = domainBuilder
                    .clprLedgerConfiguration()
                    .customize(e -> e.consensusTimestamp(300L))
                    .persist();
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(e -> e.consensusTimestamp(400L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0.000000150&timestamp=lt:0.000000400")
                    .retrieve()
                    .body(ClprLedgerConfiguration.class);

            // then
            assertThat(actual).isEqualTo(ledgerConfigurationMapper.map(inWindow));
        }

        @ParameterizedTest
        @CsvSource({
            "eq:0.000000200, 200",
            "lte:0.000000200, 200",
            "lt:0.000000200, 100",
            "gte:0.000000200, 300",
            "gt:0.000000200, 300",
        })
        void timestampOperators(String timestamp, long expected) {
            // given
            for (final long ts : new long[] {100L, 200L, 300L}) {
                domainBuilder
                        .clprLedgerConfiguration()
                        .customize(e -> e.consensusTimestamp(ts))
                        .persist();
            }

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp={timestamp}", timestamp)
                    .retrieve()
                    .body(ClprLedgerConfiguration.class);

            // then
            assertThat(actual.getConsensusTimestamp()).isEqualTo("0.%09d".formatted(expected));
        }

        @Test
        void timestampRangeIsNotLimited() {
            // given
            final var entity = domainBuilder
                    .clprLedgerConfiguration()
                    .customize(e -> e.consensusTimestamp(100L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0&timestamp=lte:1000000000")
                    .retrieve()
                    .body(ClprLedgerConfiguration.class);

            // then
            assertThat(actual).isEqualTo(ledgerConfigurationMapper.map(entity));
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "timestamp=ne:1",
                    "timestamp=abc",
                    "timestamp=gt:1&timestamp=gt:2",
                    "timestamp=gte:2&timestamp=lte:1",
                    "timestamp=1&timestamp=2&timestamp=3",
                })
        void invalidTimestamp(String query) {
            // given
            domainBuilder.clprLedgerConfiguration().persist();

            // when / then
            assertThatThrownBy(
                            () -> restClient.get().uri("?" + query).retrieve().toBodilessEntity())
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        @Test
        void notFound() {
            validateError(
                    () -> restClient.get().uri("").retrieve().body(ClprLedgerConfiguration.class),
                    HttpClientErrorException.NotFound.class,
                    "CLPR ledger configuration not found");
        }

        @Test
        void notFoundInRange() {
            // given
            domainBuilder
                    .clprLedgerConfiguration()
                    .customize(c -> c.consensusTimestamp(200L))
                    .persist();

            // when / then
            validateError(
                    () -> restClient
                            .get()
                            .uri("?timestamp=lt:0.000000100")
                            .retrieve()
                            .body(ClprLedgerConfiguration.class),
                    HttpClientErrorException.NotFound.class,
                    "CLPR ledger configuration not found");
        }

        @Test
        void invalidRange() {
            validateError(
                    () -> restClient
                            .get()
                            .uri("?timestamp=gt:0.000000200&timestamp=lt:0.000000100")
                            .retrieve()
                            .body(ClprLedgerConfiguration.class),
                    HttpClientErrorException.BadRequest.class,
                    "Invalid range provided for timestamp");
        }
    }

    @DisplayName("/api/v1/clpr/endpoint-manifest")
    @Nested
    final class EndpointManifestEndpointTest extends EndpointTest {

        @Override
        protected String getUrl() {
            return "clpr/endpoint-manifest";
        }

        @Override
        protected RequestHeadersSpec<?> defaultRequest(RequestHeadersUriSpec<?> uriSpec) {
            domainBuilder.clprEndpointManifest().persist();
            return uriSpec.uri("");
        }

        @Test
        void latest() {
            // given
            domainBuilder
                    .clprEndpointManifest()
                    .customize(m -> m.consensusTimestamp(100L))
                    .persist();
            final var latest = domainBuilder
                    .clprEndpointManifest()
                    .customize(m -> m.consensusTimestamp(200L))
                    .persist();

            // when
            final var actual = restClient.get().uri("").retrieve().body(ClprEndpointManifest.class);

            // then
            assertThat(actual).isEqualTo(endpointManifestMapper.map(latest));
            assertThat(actual.getEndpoints()).hasSize(1);
        }

        @Test
        void timestamp() {
            // given
            final var older = domainBuilder
                    .clprEndpointManifest()
                    .customize(m -> m.consensusTimestamp(100L))
                    .persist();
            domainBuilder
                    .clprEndpointManifest()
                    .customize(m -> m.consensusTimestamp(200L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=lte:0.000000150")
                    .retrieve()
                    .body(ClprEndpointManifest.class);

            // then
            assertThat(actual).isEqualTo(endpointManifestMapper.map(older));
        }

        @Test
        void timestampBoundedWindowReturnsLatestInWindow() {
            // given
            domainBuilder
                    .clprEndpointManifest()
                    .customize(e -> e.consensusTimestamp(100L))
                    .persist();
            domainBuilder
                    .clprEndpointManifest()
                    .customize(e -> e.consensusTimestamp(200L))
                    .persist();
            final var inWindow = domainBuilder
                    .clprEndpointManifest()
                    .customize(e -> e.consensusTimestamp(300L))
                    .persist();
            domainBuilder
                    .clprEndpointManifest()
                    .customize(e -> e.consensusTimestamp(400L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0.000000150&timestamp=lt:0.000000400")
                    .retrieve()
                    .body(ClprEndpointManifest.class);

            // then
            assertThat(actual).isEqualTo(endpointManifestMapper.map(inWindow));
        }

        @ParameterizedTest
        @CsvSource({
            "eq:0.000000200, 200",
            "lte:0.000000200, 200",
            "lt:0.000000200, 100",
            "gte:0.000000200, 300",
            "gt:0.000000200, 300",
        })
        void timestampOperators(String timestamp, long expected) {
            // given
            for (final long ts : new long[] {100L, 200L, 300L}) {
                domainBuilder
                        .clprEndpointManifest()
                        .customize(e -> e.consensusTimestamp(ts))
                        .persist();
            }

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp={timestamp}", timestamp)
                    .retrieve()
                    .body(ClprEndpointManifest.class);

            // then
            assertThat(actual.getConsensusTimestamp()).isEqualTo("0.%09d".formatted(expected));
        }

        @Test
        void timestampRangeIsNotLimited() {
            // given
            final var entity = domainBuilder
                    .clprEndpointManifest()
                    .customize(e -> e.consensusTimestamp(100L))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0&timestamp=lte:1000000000")
                    .retrieve()
                    .body(ClprEndpointManifest.class);

            // then
            assertThat(actual).isEqualTo(endpointManifestMapper.map(entity));
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "timestamp=ne:1",
                    "timestamp=abc",
                    "timestamp=gt:1&timestamp=gt:2",
                    "timestamp=gte:2&timestamp=lte:1",
                    "timestamp=1&timestamp=2&timestamp=3",
                })
        void invalidTimestamp(String query) {
            // given
            domainBuilder.clprEndpointManifest().persist();

            // when / then
            assertThatThrownBy(
                            () -> restClient.get().uri("?" + query).retrieve().toBodilessEntity())
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        @Test
        void notFound() {
            validateError(
                    () -> restClient.get().uri("").retrieve().body(ClprEndpointManifest.class),
                    HttpClientErrorException.NotFound.class,
                    "CLPR endpoint manifest not found");
        }
    }

    private static String hex(byte[] bytes) {
        return "0x" + HexFormat.of().formatHex(bytes);
    }

    private static List<ClprChannelDto> asData(AbstractClprChannel... channels) {
        return Arrays.stream(channels).map(ClprControllerTest::toDto).toList();
    }

    @SneakyThrows
    private static ClprChannelDto toDto(AbstractClprChannel channel) {
        final var throttle = channel.getPeerThrottle() != null ? channel.getPeerThrottle() : new ClprThrottle();
        final var range = channel.getTimestampRange();
        final var manifest = channel.getEndpointManifest();
        return ClprChannelDto.builder()
                .ackedMessageId(channel.getAckedMessageId())
                .chainId(channel.getChainId())
                .channelContext(channel.getChannelContext())
                .channelId(channel.getChannelId())
                .configProofBytes(channel.getConfigProofBytes())
                .createdTimestamp(channel.getCreatedTimestamp())
                .endpointManifest(
                        manifest != null ? ObjectToStringSerializer.OBJECT_MAPPER.writeValueAsString(manifest) : null)
                .endpointManifestProofBytes(channel.getEndpointManifestProofBytes())
                .endpointManifestVersion(channel.getEndpointManifestVersion())
                .lastConfigTimestamp(channel.getLastConfigTimestamp())
                .nextMessageId(channel.getNextMessageId())
                .ownershipCommitment(channel.getOwnershipCommitment())
                .peerConfigTimestamp(channel.getPeerConfigTimestamp())
                .peerMaxGasPerMessage(throttle.getMaxGasPerMessage())
                .peerMaxLocalEndpoints(throttle.getMaxLocalEndpoints())
                .peerMaxMessagePayloadBytes(throttle.getMaxMessagePayloadBytes())
                .peerMaxMessagesPerBundle(throttle.getMaxMessagesPerBundle())
                .peerMaxPeerEndpoints(throttle.getMaxPeerEndpoints())
                .peerMaxQueueDepth(throttle.getMaxQueueDepth())
                .peerMaxSyncBytes(throttle.getMaxSyncBytes())
                .publicKey(channel.getPublicKey())
                .receivedMessageId(channel.getReceivedMessageId())
                .receivedRunningHash(channel.getReceivedRunningHash())
                .sentRunningHash(channel.getSentRunningHash())
                .signature(channel.getSignature())
                .signatureScheme(channel.getSignatureScheme())
                .status(channel.getStatus())
                .timestampLower(range.lowerEndpoint())
                .timestampUpper(range.hasUpperBound() ? range.upperEndpoint() : null)
                .trustAnchor(channel.getTrustAnchor())
                .trustAnchorId(channel.getTrustAnchorId())
                .verifierContractId(channel.getVerifierContractId().getId())
                .verifierFingerprint(channel.getVerifierFingerprint())
                .build();
    }

    private ClprChannel persistChannel(long createdTimestamp, ClprChannelStatus status) {
        return persistChannel(domainBuilder.bytes(32), createdTimestamp, status, Range.atLeast(createdTimestamp));
    }

    private ClprChannel persistChannel(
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

    private ClprChannelPendingCommitment persistPending(long createdTimestamp, ClprPendingCommitmentStatus status) {
        final var builder = ClprChannelPendingCommitment.builder()
                .createdTimestamp(createdTimestamp)
                .ownershipCommitment(domainBuilder.bytes(32))
                .status(status)
                .timestampRange(Range.atLeast(createdTimestamp));
        return domainBuilder.wrap(builder, builder::build).persist();
    }
}

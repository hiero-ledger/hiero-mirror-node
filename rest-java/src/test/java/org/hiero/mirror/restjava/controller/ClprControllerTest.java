// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import java.util.HexFormat;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannelHistory;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.rest.model.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelsResponse;
import org.hiero.mirror.rest.model.ClprConnectorsResponse;
import org.hiero.mirror.rest.model.ClprEndpointManifest;
import org.hiero.mirror.rest.model.ClprLedgerConfiguration;
import org.hiero.mirror.restjava.mapper.ClprChannelMapper;
import org.hiero.mirror.restjava.mapper.ClprConnectorMapper;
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
    private final ClprConnectorMapper connectorMapper;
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
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable)
                    () -> restClient.get().uri("?" + query).retrieve().toBodilessEntity();

            // then
            org.assertj.core.api.Assertions.assertThatThrownBy(callable)
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }
    }

    @DisplayName("/api/v1/clpr/channels/{channelId}/connectors")
    @Nested
    final class ConnectorsEndpointTest extends EndpointTest {

        private final byte[] channelId = domainBuilder.bytes(32);

        @Override
        protected String getUrl() {
            return "clpr/channels/{channelId}/connectors";
        }

        @Override
        protected RequestHeadersSpec<?> defaultRequest(RequestHeadersUriSpec<?> uriSpec) {
            persistConnector(channelId, 100L, false);
            return uriSpec.uri("", hex(channelId));
        }

        @Test
        void list() {
            // given
            final var connector1 = persistConnector(channelId, 100L, false);
            final var connector2 = persistConnector(channelId, 200L, true);
            persistConnector(domainBuilder.bytes(32), 300L, false); // another channel

            // when
            final var actual =
                    restClient.get().uri("", hex(channelId)).retrieve().toEntity(ClprConnectorsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getConnectors()).isEqualTo(connectorMapper.map(List.of(connector2, connector1)));
                assertThat(response.getLinks().getNext()).isNull();
            });
            // Based on application.yml response headers configuration
            assertThat(actual.getHeaders().getCacheControl()).isEqualTo("public, max-age=5");
        }

        @Test
        void empty() {
            // when
            final var actual =
                    restClient.get().uri("", hex(channelId)).retrieve().body(ClprConnectorsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getConnectors()).isEmpty();
        }

        @Test
        void orderAndDeleted() {
            // given
            final var active = persistConnector(channelId, 100L, false);
            final var deleted = persistConnector(channelId, 200L, true);
            final var active2 = persistConnector(channelId, 300L, false);

            // when
            final var actual = restClient
                    .get()
                    .uri("?order=asc", hex(channelId))
                    .retrieve()
                    .body(ClprConnectorsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getConnectors()).isEqualTo(connectorMapper.map(List.of(active, deleted, active2)));
        }

        @Test
        void timestampBounds() {
            // given
            persistConnector(channelId, 100L, false);
            final var inRange = persistConnector(channelId, 200L, false);
            persistConnector(channelId, 300L, false);

            // when
            final var actual = restClient
                    .get()
                    .uri("?timestamp=gte:0.000000200&timestamp=lt:0.000000300", hex(channelId))
                    .retrieve()
                    .body(ClprConnectorsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getConnectors()).isEqualTo(connectorMapper.map(List.of(inRange)));
        }

        @Test
        void limitAndNextLink() {
            // given
            persistConnector(channelId, 100L, false);
            final var connector2 = persistConnector(channelId, 200L, false);
            final var connector3 = persistConnector(channelId, 300L, false);

            // when
            final var actual =
                    restClient.get().uri("?limit=2", hex(channelId)).retrieve().toEntity(ClprConnectorsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getConnectors()).isEqualTo(connectorMapper.map(List.of(connector3, connector2)));
                assertThat(response.getLinks().getNext())
                        .isEqualTo("/api/v1/clpr/channels/" + hex(channelId)
                                + "/connectors?limit=2&timestamp=lt:0.000000200");
            });
        }

        @Test
        void byConnectorId() {
            // given
            final var connector = persistConnector(channelId, 100L, false);
            persistConnector(channelId, 200L, false);

            // when
            final var actual = restClient
                    .get()
                    .uri("?connector.id={id}", hex(channelId), hex(connector.getConnectorId()))
                    .retrieve()
                    .toEntity(ClprConnectorsResponse.class);

            // then
            assertThat(actual.getBody()).isNotNull().satisfies(response -> {
                assertThat(response.getConnectors()).isEqualTo(connectorMapper.map(List.of(connector)));
                assertThat(response.getLinks().getNext()).isNull();
            });
        }

        @Test
        void byConnectorIdNotFound() {
            // when
            final var actual = restClient
                    .get()
                    .uri("?connector.id={id}", hex(channelId), hex(domainBuilder.bytes(32)))
                    .retrieve()
                    .body(ClprConnectorsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getConnectors()).isEmpty();
        }

        @Test
        void byConnectorIdAsOfTimestamp() {
            // given
            final var connectorId = domainBuilder.bytes(32);
            domainBuilder
                    .clprConnectorHistory()
                    .customize(b -> b.channelId(channelId)
                            .connectorId(connectorId)
                            .createdTimestamp(100L)
                            .deleted(false)
                            .timestampRange(Range.closedOpen(100L, 200L)))
                    .persist();
            domainBuilder
                    .clprConnector()
                    .customize(b -> b.channelId(channelId)
                            .connectorId(connectorId)
                            .createdTimestamp(100L)
                            .deleted(true)
                            .timestampRange(Range.atLeast(200L)))
                    .persist();

            // when
            final var actual = restClient
                    .get()
                    .uri("?connector.id={id}&timestamp=eq:0.000000150", hex(channelId), hex(connectorId))
                    .retrieve()
                    .body(ClprConnectorsResponse.class);

            // then
            assertThat(actual).isNotNull();
            assertThat(actual.getConnectors())
                    .singleElement()
                    .satisfies(connector -> assertThat(connector.getDeleted()).isFalse());
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "connector.id=0x1234",
                    "connector.id=eq:0x1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809",
                    "connector.id=gt:0x1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809",
                    "limit=0",
                    "limit=101",
                    "order=up",
                    "timestamp=ne:1",
                    "timestamp=abc",
                    "timestamp=gt:1&timestamp=gt:2",
                    "timestamp=gte:2&timestamp=lte:1",
                })
        void invalidParameters(String query) {
            // when
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable) () ->
                    restClient.get().uri("?" + query, hex(channelId)).retrieve().toBodilessEntity();

            // then
            org.assertj.core.api.Assertions.assertThatThrownBy(callable)
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {"0x1234", "xyz"})
        void invalidChannelId(String invalidChannelId) {
            // when
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable)
                    () -> restClient.get().uri("", invalidChannelId).retrieve().toBodilessEntity();

            // then
            org.assertj.core.api.Assertions.assertThatThrownBy(callable)
                    .isInstanceOf(HttpClientErrorException.BadRequest.class);
        }

        @Test
        void invalidChannelIdWithEqPrefix() {
            // given an eq: prefix, which is not accepted for the channel id
            persistConnector(channelId, 100L, false);

            // when
            final var callable = (org.assertj.core.api.ThrowableAssert.ThrowingCallable) () ->
                    restClient.get().uri("", "eq:" + hex(channelId)).retrieve().toBodilessEntity();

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

        @Test
        void notFoundInRange() {
            // given
            domainBuilder
                    .clprEndpointManifest()
                    .customize(m -> m.consensusTimestamp(200L))
                    .persist();

            // when / then
            validateError(
                    () -> restClient
                            .get()
                            .uri("?timestamp=lt:0.000000100")
                            .retrieve()
                            .body(ClprEndpointManifest.class),
                    HttpClientErrorException.NotFound.class,
                    "CLPR endpoint manifest not found");
        }

        @Test
        void invalidRange() {
            validateError(
                    () -> restClient
                            .get()
                            .uri("?timestamp=gt:0.000000200&timestamp=lt:0.000000100")
                            .retrieve()
                            .body(ClprEndpointManifest.class),
                    HttpClientErrorException.BadRequest.class,
                    "Invalid range provided for timestamp");
        }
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

    private ClprConnector persistConnector(byte[] channelId, long createdTimestamp, boolean deleted) {
        return domainBuilder
                .clprConnector()
                .customize(b -> b.channelId(channelId)
                        .createdTimestamp(createdTimestamp)
                        .deleted(deleted)
                        .timestampRange(Range.atLeast(createdTimestamp)))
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

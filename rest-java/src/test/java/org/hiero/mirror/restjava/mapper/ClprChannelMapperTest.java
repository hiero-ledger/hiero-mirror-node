// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE_VALUE;
import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PAUSED_VALUE;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Range;
import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprServiceEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class ClprChannelMapperTest {

    private ClprChannelMapper mapper;

    @BeforeEach
    void setup() {
        mapper = new ClprChannelMapperImpl(new BytesMapperImpl(), new CommonMapperImpl());
    }

    @Test
    void map() {
        // given
        final var verifierContractId = EntityId.of(456L);
        final var channel = channel()
                .channelContext(new byte[] {0x1a, 0x2b})
                .channelId(new byte[] {0x01, 0x02, 0x03})
                .configProofBytes(new byte[] {0x11})
                .createdTimestamp(1_000_000_000L)
                .endpointManifestProofBytes(new byte[] {0x33, 0x44})
                .endpointManifestProofTimestamp(5_000_000_000L)
                .endpointManifestVersion(3L)
                .lastConfigTimestamp(2_000_000_000L)
                .nextMessageId(48L)
                .peerConfigTimestamp(3_000_000_000L)
                .peerManifestRecovered(true)
                .peerThrottle(new ClprThrottle(15_000_000L, 39L, 8192L, 100L, 39L, 1000L, 4_194_304L))
                .peerVerifier(new byte[] {0x55, (byte) 0xaa, (byte) 0xbb})
                .receivedMessageId(52L)
                .receivedRunningHash(new byte[] {(byte) 0xbb})
                .salt(new byte[] {0x7a, (byte) 0xb3})
                .sentRunningHash(new byte[] {(byte) 0xaa})
                .timestampRange(Range.atLeast(4_000_000_000L))
                .trustAnchor(new byte[] {0x33})
                .trustAnchorId(new byte[] {(byte) 0x9f})
                .verifierContractId(verifierContractId)
                .verifierFingerprint(new byte[] {0x55, (byte) 0xaa, (byte) 0xbb})
                .build();

        // when
        final var actual = mapper.map(channel);

        // then
        assertThat(actual.getAckedMessageId()).isEqualTo(47L);
        assertThat(actual.getChainId()).isEqualTo("eip155:1");
        assertThat(actual.getChannelContext()).isEqualTo("0x1a2b");
        assertThat(actual.getChannelId()).isEqualTo("0x010203");
        assertThat(actual.getConfigProofBytes()).isEqualTo("0x11");
        assertThat(actual.getCreatedTimestamp()).isEqualTo("1.000000000");
        assertThat(actual.getEndpointManifestProofBytes()).isEqualTo("0x3344");
        assertThat(actual.getEndpointManifestProofTimestamp()).isEqualTo("5.000000000");
        assertThat(actual.getEndpointManifestVersion()).isEqualTo(3L);
        assertThat(actual.getLastConfigTimestamp()).isEqualTo("2.000000000");
        assertThat(actual.getNextMessageId()).isEqualTo(48L);
        assertThat(actual.getPeerConfigTimestamp()).isEqualTo("3.000000000");
        assertThat(actual.getPeerManifestRecovered()).isTrue();
        assertThat(actual.getPeerVerifier()).isEqualTo("0x55aabb");
        assertThat(actual.getReceivedMessageId()).isEqualTo(52L);
        assertThat(actual.getReceivedRunningHash()).isEqualTo("0xbb");
        assertThat(actual.getSalt()).isEqualTo("0x7ab3");
        assertThat(actual.getSentRunningHash()).isEqualTo("0xaa");
        assertThat(actual.getStatus()).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(actual.getTimestamp().getFrom()).isEqualTo("4.000000000");
        assertThat(actual.getTimestamp().getTo()).isNull();
        assertThat(actual.getTrustAnchor()).isEqualTo("0x33");
        assertThat(actual.getTrustAnchorId()).isEqualTo("0x9f");
        assertThat(actual.getVerifierContractId()).isEqualTo(verifierContractId.toString());
        assertThat(actual.getVerifierFingerprint()).isEqualTo("0x55aabb");

        assertThat(actual.getPeerThrottles()).satisfies(throttles -> {
            assertThat(throttles.getMaxGasPerMessage()).isEqualTo(15_000_000L);
            assertThat(throttles.getMaxLocalEndpoints()).isEqualTo(39L);
            assertThat(throttles.getMaxMessagePayloadBytes()).isEqualTo(8192L);
            assertThat(throttles.getMaxMessagesPerBundle()).isEqualTo(100L);
            assertThat(throttles.getMaxPeerEndpoints()).isEqualTo(39L);
            assertThat(throttles.getMaxQueueDepth()).isEqualTo(1000L);
            assertThat(throttles.getMaxSyncBytes()).isEqualTo(4_194_304L);
        });

        assertThat(actual.getEndpointManifest()).satisfies(manifest -> {
            assertThat(manifest.getVersion()).isEqualTo(3L);
            assertThat(manifest.getEndpoints()).singleElement().satisfies(endpoint -> {
                assertThat(endpoint.getAccountId()).isNull();
                assertThat(endpoint.getServiceEndpoint().getIpAddress()).isEqualTo("10.0.0.5");
                assertThat(endpoint.getServiceEndpoint().getPort()).isEqualTo(50211);
                assertThat(endpoint.getTlsCertificate()).isNull();
            });
        });
    }

    @Test
    void mapSerializesToDesignDocResponse() throws Exception {
        // given
        final var channel = channel()
                .channelContext(new byte[] {0x1a, 0x2b, 0x3c})
                .channelId(new byte[] {0x1a, 0x2b, 0x3c})
                .configProofBytes(new byte[] {0x11, 0x22})
                .createdTimestamp(1726874200_000000000L)
                .endpointManifestProofBytes(new byte[] {0x33, 0x44})
                .endpointManifestProofTimestamp(1726874250_000000000L)
                .endpointManifestVersion(3L)
                .lastConfigTimestamp(1726874345_123456789L)
                .nextMessageId(48L)
                .peerConfigTimestamp(1726874300_000000000L)
                .peerManifestRecovered(false)
                .peerThrottle(new ClprThrottle(15_000_000L, 39L, 8192L, 100L, 39L, 1000L, 4_194_304L))
                .peerVerifier(new byte[] {0x55, (byte) 0xaa, (byte) 0xbb})
                .receivedMessageId(52L)
                .receivedRunningHash(new byte[] {(byte) 0xbb, 0x22})
                .salt(new byte[] {0x7a, (byte) 0xb3, (byte) 0xf1})
                .sentRunningHash(new byte[] {(byte) 0xaa, 0x11})
                .timestampRange(Range.atLeast(1726874345_123456789L))
                .trustAnchor(new byte[] {0x33, 0x44})
                .trustAnchorId(new byte[] {(byte) 0x9f, (byte) 0x8e})
                .verifierContractId(EntityId.of(456L))
                .verifierFingerprint(new byte[] {0x55, (byte) 0xaa, (byte) 0xbb})
                .build();
        final var expected = """
                {
                  "acked_message_id": 47,
                  "chain_id": "eip155:1",
                  "channel_context": "0x1a2b3c",
                  "channel_id": "0x1a2b3c",
                  "config_proof_bytes": "0x1122",
                  "created_timestamp": "1726874200.000000000",
                  "endpoint_manifest": {
                    "endpoints": [{"account_id": null, "service_endpoint": {"ip_address": "10.0.0.5", "port": 50211}, "tls_certificate": null}],
                    "version": 3
                  },
                  "endpoint_manifest_proof_bytes": "0x3344",
                  "endpoint_manifest_proof_timestamp": "1726874250.000000000",
                  "endpoint_manifest_version": 3,
                  "last_config_timestamp": "1726874345.123456789",
                  "next_message_id": 48,
                  "peer_config_timestamp": "1726874300.000000000",
                  "peer_manifest_recovered": false,
                  "peer_throttles": {
                    "max_gas_per_message": 15000000,
                    "max_local_endpoints": 39,
                    "max_message_payload_bytes": 8192,
                    "max_messages_per_bundle": 100,
                    "max_peer_endpoints": 39,
                    "max_queue_depth": 1000,
                    "max_sync_bytes": 4194304
                  },
                  "peer_verifier": "0x55aabb",
                  "received_message_id": 52,
                  "received_running_hash": "0xbb22",
                  "salt": "0x7ab3f1",
                  "sent_running_hash": "0xaa11",
                  "status": "ACTIVE",
                  "timestamp": {"from": "1726874345.123456789", "to": null},
                  "trust_anchor": "0x3344",
                  "trust_anchor_id": "0x9f8e",
                  "verifier_contract_id": "0.0.456",
                  "verifier_fingerprint": "0x55aabb"
                }
                """;

        // when
        final var objectMapper = new ObjectMapper();
        final var actual = objectMapper.readTree(objectMapper.writeValueAsString(mapper.map(channel)));

        // then
        assertThat(actual).isEqualTo(objectMapper.readTree(expected));
    }

    @Test
    void mapEndpointManifestIncludesOptionalEndpointFields() {
        // given
        final var channel = channel()
                .endpointManifest(List.of(ClprEndpoint.builder()
                        .accountId(new byte[] {0x01})
                        .serviceEndpoint(new ClprServiceEndpoint("10.0.0.5", 50211))
                        .tlsCertificate(new byte[] {0x02, 0x03})
                        .build()))
                .build();

        // when
        final var actual = mapper.map(channel);

        // then
        assertThat(actual.getEndpointManifest().getEndpoints()).singleElement().satisfies(endpoint -> {
            assertThat(endpoint.getAccountId()).isEqualTo("0x01");
            assertThat(endpoint.getServiceEndpoint().getIpAddress()).isEqualTo("10.0.0.5");
            assertThat(endpoint.getServiceEndpoint().getPort()).isEqualTo(50211);
            assertThat(endpoint.getTlsCertificate()).isEqualTo("0x0203");
        });
    }

    @Test
    void mapStatuses() {
        // when / then
        assertThat(mapper.mapStatus(ACTIVE_VALUE)).isEqualTo(ClprChannelStatus.ACTIVE);
        assertThat(mapper.mapStatus(PAUSED_VALUE)).isEqualTo(ClprChannelStatus.PAUSED);
    }

    @Test
    void mapUnknownStatus() {
        // when / then
        assertThat(mapper.mapStatus(Integer.MAX_VALUE)).isEqualTo(ClprChannelStatus.UNRECOGNIZED);
    }

    @Test
    void mapNullableFields() {
        // given
        final var channel = channel().status(PAUSED_VALUE).build();

        // when
        final var actual = mapper.map(channel);

        // then
        assertThat(actual.getStatus()).isEqualTo(ClprChannelStatus.PAUSED);
        assertThat(actual.getEndpointManifestProofTimestamp()).isNull();
        assertThat(actual.getLastConfigTimestamp()).isNull();
        assertThat(actual.getPeerConfigTimestamp()).isNull();
        assertThat(actual.getPeerThrottles()).isNull();
        assertThat(actual.getTimestamp().getTo()).isNull();
    }

    /** A channel with the fields the mapper dereferences set, and the nullable ones left null. */
    private static ClprChannel.ClprChannelBuilder<?, ?> channel() {
        return ClprChannel.builder()
                .ackedMessageId(47L)
                .chainId("eip155:1")
                .endpointManifest(List.of(ClprEndpoint.builder()
                        .serviceEndpoint(new ClprServiceEndpoint("10.0.0.5", 50211))
                        .build()))
                .endpointManifestVersion(1L)
                .status(ACTIVE_VALUE)
                .timestampRange(Range.atLeast(1L))
                .verifierContractId(EntityId.of(1L));
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.forNumber;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_BYTES;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import com.google.common.collect.Range;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelEndpointManifest;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.hiero.mirror.rest.model.ClprPeerThrottles;
import org.hiero.mirror.rest.model.TimestampRangeNullable;
import org.jspecify.annotations.Nullable;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/** Maps channels to the API model. */
@Mapper(config = MapperConfiguration.class)
public interface ClprChannelMapper
        extends CollectionMapper<org.hiero.mirror.common.domain.clpr.ClprChannel, ClprChannel> {

    @Mapping(target = "channelContext", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "channelId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "configProofBytes", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "endpointManifestProofBytes", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "peerVerifier", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "receivedRunningHash", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "salt", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "sentRunningHash", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "trustAnchor", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "trustAnchorId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "verifierFingerprint", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "createdTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "endpointManifestProofTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "lastConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "peerConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "status", expression = "java(mapStatus(channel.getStatus()))")
    @Mapping(target = "endpointManifest", expression = "java(mapEndpointManifest(channel))")
    @Mapping(target = "peerThrottles", expression = "java(mapPeerThrottles(channel.getPeerThrottle()))")
    @Mapping(target = "timestamp", expression = "java(mapTimestampRange(channel.getTimestampRange()))")
    @Mapping(target = "verifierContractId", expression = "java(channel.getVerifierContractId().toString())")
    @Override
    ClprChannel map(org.hiero.mirror.common.domain.clpr.ClprChannel channel);

    default Map<String, Object> mapEndpoint(ClprEndpoint endpoint) {
        final var map = new LinkedHashMap<String, Object>();
        map.put("account_id", hex(endpoint.getAccountId()));

        final var serviceEndpoint = endpoint.getServiceEndpoint();
        if (serviceEndpoint != null) {
            final var serviceEndpointMap = new LinkedHashMap<String, Object>();
            serviceEndpointMap.put("ip_address", serviceEndpoint.ipAddress());
            serviceEndpointMap.put("port", serviceEndpoint.port());
            map.put("service_endpoint", serviceEndpointMap);
        }

        map.put("tls_certificate", hex(endpoint.getTlsCertificate()));
        map.values().removeIf(Objects::isNull);
        return map;
    }

    /** Builds the API's {@code {endpoints, version}} object from the stored endpoint list and version. */
    default ClprChannelEndpointManifest mapEndpointManifest(org.hiero.mirror.common.domain.clpr.ClprChannel channel) {
        final var endpoints = new ArrayList<Map<String, Object>>();
        for (final var endpoint : channel.getEndpointManifest()) {
            endpoints.add(mapEndpoint(endpoint));
        }

        return new ClprChannelEndpointManifest().endpoints(endpoints).version(channel.getEndpointManifestVersion());
    }

    default @Nullable ClprPeerThrottles mapPeerThrottles(@Nullable ClprThrottle throttle) {
        if (throttle == null) {
            return null;
        }

        return new ClprPeerThrottles()
                .maxGasPerMessage(throttle.getMaxGasPerMessage())
                .maxLocalEndpoints(throttle.getMaxLocalEndpoints())
                .maxMessagePayloadBytes(throttle.getMaxMessagePayloadBytes())
                .maxMessagesPerBundle(throttle.getMaxMessagesPerBundle())
                .maxPeerEndpoints(throttle.getMaxPeerEndpoints())
                .maxQueueDepth(throttle.getMaxQueueDepth())
                .maxSyncBytes(throttle.getMaxSyncBytes());
    }

    /** The stored value is the proto wire number. */
    default ClprChannelStatus mapStatus(int number) {
        return ClprChannelStatus.fromValue(forNumber(number).name());
    }

    default TimestampRangeNullable mapTimestampRange(Range<Long> range) {
        return new TimestampRangeNullable()
                .from(DomainUtils.toTimestamp(range.lowerEndpoint()))
                .to(range.hasUpperBound() ? DomainUtils.toTimestamp(range.upperEndpoint()) : null);
    }

    private static String hex(byte[] source) {
        return source != null ? "0x" + HexFormat.of().formatHex(source) : null;
    }
}

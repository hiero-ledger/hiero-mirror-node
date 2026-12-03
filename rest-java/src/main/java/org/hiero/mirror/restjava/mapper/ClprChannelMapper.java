// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.forNumber;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_BYTES;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.rest.model.ClprChannelEndpoint;
import org.hiero.mirror.rest.model.ClprChannelInfo;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/** Maps channels to the API model. */
@Mapper(config = MapperConfiguration.class)
public interface ClprChannelMapper extends CollectionMapper<ClprChannel, ClprChannelInfo> {

    @Mapping(target = "channelContext", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "channelId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "configProofBytes", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "createdTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "endpointManifest.endpoints", source = "endpointManifest")
    @Mapping(target = "endpointManifest.version", source = "endpointManifestVersion")
    @Mapping(target = "endpointManifestProofBytes", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "endpointManifestProofTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "lastConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "peerConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "peerThrottles", source = "peerThrottle")
    @Mapping(target = "peerVerifier", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "receivedRunningHash", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "salt", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "sentRunningHash", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "timestamp", source = "timestampRange")
    @Mapping(target = "trustAnchor", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "trustAnchorId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "verifierFingerprint", qualifiedByName = QUALIFIER_BYTES)
    @Override
    ClprChannelInfo map(ClprChannel channel);

    @Mapping(target = "accountId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "tlsCertificate", qualifiedByName = QUALIFIER_BYTES)
    ClprChannelEndpoint map(ClprEndpoint endpoint);

    /** The stored value is the proto wire number. */
    default ClprChannelStatus mapStatus(Integer number) {
        return ClprChannelStatus.fromValue(forNumber(number).name());
    }
}

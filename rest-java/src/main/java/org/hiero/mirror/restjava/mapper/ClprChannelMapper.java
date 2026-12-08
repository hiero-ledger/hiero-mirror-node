// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.forNumber;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.rest.model.ClprChannel;
import org.hiero.mirror.rest.model.ClprChannelEndpoint;
import org.hiero.mirror.rest.model.ClprChannelStatus;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/** Maps channels to the API model. */
@Mapper(config = MapperConfiguration.class, uses = BytesMapper.class)
public interface ClprChannelMapper
        extends CollectionMapper<org.hiero.mirror.common.domain.clpr.ClprChannel, ClprChannel> {

    @Mapping(target = "createdTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "endpointManifest.endpoints", source = "endpointManifest")
    @Mapping(target = "endpointManifest.version", source = "endpointManifestVersion")
    @Mapping(target = "endpointManifestProofTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "lastConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "peerConfigTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "peerThrottles", source = "peerThrottle")
    @Mapping(target = "timestamp", source = "timestampRange")
    @Override
    ClprChannel map(org.hiero.mirror.common.domain.clpr.ClprChannel channel);

    ClprChannelEndpoint map(ClprEndpoint endpoint);

    /** The stored value is the proto wire number. */
    default ClprChannelStatus mapStatus(Integer number) {
        return ClprChannelStatus.fromValue(forNumber(number).name());
    }
}

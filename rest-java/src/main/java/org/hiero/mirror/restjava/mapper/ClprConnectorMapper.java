// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_BYTES;
import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.rest.model.ClprConnectorInfo;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

@Mapper(config = MapperConfiguration.class)
public interface ClprConnectorMapper extends CollectionMapper<ClprConnector, ClprConnectorInfo> {

    String QUALIFIER_LOCKED_STAKE = "lockedStake";

    @Mapping(target = "channelId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "connectorId", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "createdTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "lockedStake", qualifiedByName = QUALIFIER_LOCKED_STAKE)
    @Mapping(target = "identityKey", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(target = "salt", qualifiedByName = QUALIFIER_BYTES)
    @Mapping(source = "timestampRange", target = "timestamp")
    @Override
    ClprConnectorInfo map(ClprConnector connector);

    /** The stake is a string in the API since it's a tinybar amount, which can exceed what a JSON number holds. */
    @Named(QUALIFIER_LOCKED_STAKE)
    default String mapLockedStake(Long lockedStake) {
        return lockedStake != null ? lockedStake.toString() : null;
    }
}

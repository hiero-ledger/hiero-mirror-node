// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.mapper;

import static org.hiero.mirror.restjava.mapper.CommonMapper.QUALIFIER_TIMESTAMP;

import org.hiero.mirror.rest.model.ClprConnector;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

/** Maps connectors to the API model. */
@Mapper(config = MapperConfiguration.class, uses = BytesMapper.class)
public interface ClprConnectorMapper
        extends CollectionMapper<org.hiero.mirror.common.domain.clpr.ClprConnector, ClprConnector> {

    String QUALIFIER_LOCKED_STAKE = "lockedStake";

    @Mapping(target = "createdTimestamp", qualifiedByName = QUALIFIER_TIMESTAMP)
    @Mapping(target = "lockedStake", qualifiedByName = QUALIFIER_LOCKED_STAKE)
    @Mapping(target = "timestamp", source = "timestampRange")
    @Override
    ClprConnector map(org.hiero.mirror.common.domain.clpr.ClprConnector connector);

    /** The stake is a string in the API since it's a tinybar amount, which can exceed what a JSON number holds. */
    @Named(QUALIFIER_LOCKED_STAKE)
    default String mapLockedStake(Long lockedStake) {
        return lockedStake != null ? lockedStake.toString() : null;
    }
}

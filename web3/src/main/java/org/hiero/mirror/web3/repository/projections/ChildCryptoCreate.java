// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import org.hiero.mirror.common.domain.entity.EntityId;
import org.jspecify.annotations.NullMarked;

/**
 * An entity created by a successful {@code CryptoCreateAccount} child record and the consensus timestamp of that record.
 */
@NullMarked
public record ChildCryptoCreate(EntityId entityId, long consensusTimestamp) {}

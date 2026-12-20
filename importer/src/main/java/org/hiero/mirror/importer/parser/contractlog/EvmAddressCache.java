// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.contractlog;

import org.hiero.mirror.common.domain.entity.EntityId;
import org.jspecify.annotations.Nullable;

/**
 * A lookup for an entity's EVM address, backed by a shared cache. Lets components that need to resolve EVM addresses
 * (e.g. receipts root calculation) reuse the same cache the synthetic log processing relies on, instead of maintaining
 * their own resolution. An entity's cached EVM address is its trimmed alias or, once synthetic log processing found it
 * has none, the placeholder that processing caches for it: its long-zero address, trimmed or not.
 */
public interface EvmAddressCache {

    /**
     * @param entityId the entity to resolve
     * @return the entity's cached EVM address, alias or placeholder, loading its alias on a miss; {@code null} if it
     *     has none
     */
    byte @Nullable [] get(EntityId entityId);

    /**
     * Caches the entity's trimmed EVM address alias or, for an entity without one, its trimmed long-zero address as a
     * placeholder.
     *
     * @param entityId   the entity
     * @param evmAddress the entity's trimmed EVM address alias or placeholder
     */
    void put(EntityId entityId, byte[] evmAddress);
}

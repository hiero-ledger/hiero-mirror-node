// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.contractlog;

import java.util.Map;
import java.util.Set;
import org.hiero.mirror.common.domain.entity.EntityId;

/**
 * A lookup for an entity's EVM address alias, backed by a shared cache. Lets components that need to resolve EVM
 * addresses (e.g. receipts root calculation) reuse the same cache the synthetic log processing relies on, instead of
 * maintaining their own resolution.
 */
public interface EvmAddressCache {

    /**
     * Resolves the entities in one lookup: cached entries are returned as is and all misses are loaded together.
     *
     * @param entityIds the ids of the entities to resolve
     * @return the EVM address of each entity the cache holds or the database has an alias for, by entity id; other
     *     entities are absent
     */
    Map<Long, byte[]> getAll(Set<Long> entityIds);

    /**
     * Caches the entity's trimmed EVM address alias.
     *
     * @param entityId   the entity
     * @param evmAddress the entity's trimmed EVM address alias
     */
    void put(EntityId entityId, byte[] evmAddress);
}

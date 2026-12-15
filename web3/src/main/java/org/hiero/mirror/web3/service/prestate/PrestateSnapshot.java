// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import java.util.Map;
import java.util.Set;
import org.hiero.mirror.common.domain.entity.Entity;
import org.jspecify.annotations.NullMarked;

/**
 * The state of the touched accounts and contracts right before and right after a transaction. The post states are only
 * loaded in diff mode.
 */
@NullMarked
record PrestateSnapshot(
        Map<Long, Balance> balances,
        Set<Long> createdIds,
        Map<Long, Entity> postEntities,
        Map<Long, Entity> preEntities) {

    record Balance(long pre, long post) {
        private static final Balance ZERO = new Balance(0L, 0L);
    }

    /**
     * The balance of the account, which is zero before and after the transaction when nothing is recorded for it.
     */
    Balance balance(final long accountId) {
        return balances.getOrDefault(accountId, Balance.ZERO);
    }
}

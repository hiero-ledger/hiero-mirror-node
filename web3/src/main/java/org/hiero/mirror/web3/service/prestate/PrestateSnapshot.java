// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import java.util.Map;
import java.util.Set;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.jspecify.annotations.NullMarked;

/**
 * The state of the touched accounts and contracts right before and right after a transaction. The post states
 * are only loaded in diff mode.
 */
@NullMarked
record PrestateSnapshot(
        Map<Long, Balance> balances,
        Set<Long> createdIds,
        Map<Long, PrestateEntity> postEntities,
        Map<Long, PrestateEntity> preEntities) {

    record Balance(long pre, long post) {
        private static final Balance ZERO = new Balance(0L, 0L);
    }

    /**
     * The balance of the account, which is zero before and after the transaction when nothing is recorded for it.
     */
    Balance balance(final Long accountId) {
        return balances.getOrDefault(accountId, Balance.ZERO);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import java.util.Map;
import java.util.Set;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.jspecify.annotations.NullMarked;

/**
 * The state of the touched accounts and contracts right before and right after a transaction. The balance changes and
 * the post states are only loaded in diff mode.
 */
@NullMarked
record PrestateSnapshot(
        Map<Long, Long> balanceChanges,
        Set<Long> createdIds,
        Map<Long, PrestateEntity> postEntities,
        Map<Long, Long> preBalances,
        Map<Long, PrestateEntity> preEntities) {

    record Balance(long pre, long post) {}

    /**
     * The balance of the account before and after the transaction, which is zero when nothing is recorded for it.
     * Without diff mode the changes are not loaded, so both are the balance before the transaction.
     */
    Balance balance(final Long accountId) {
        final long preBalance = preBalances.getOrDefault(accountId, 0L);
        return new Balance(preBalance, preBalance + balanceChanges.getOrDefault(accountId, 0L));
    }
}

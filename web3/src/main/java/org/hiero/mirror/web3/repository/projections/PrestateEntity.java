// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import org.hiero.mirror.common.domain.entity.EntityType;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The entity columns the prestate tracer needs, avoiding the load, and the caching, of the key, memo and the other
 * columns of each touched account.
 *
 * @param createdTimestamp the consensus timestamp of the creation, or zero when it is not known
 * @param timestampLower   the consensus timestamp from which the state is valid
 * @param ethereumNonce    the nonce stored with the state, or zero when there is none. A nonce update does not start a
 *                         new state, so this is the nonce at the end of the validity of the state rather than at an
 *                         arbitrary timestamp within it
 */
@NullMarked
public record PrestateEntity(
        long id,
        EntityType type,
        boolean deleted,
        byte @Nullable [] evmAddress,
        byte @Nullable [] alias,
        long createdTimestamp,
        long timestampLower,
        long ethereumNonce) {

    public boolean isAccount() {
        return type == EntityType.ACCOUNT;
    }

    public boolean isContract() {
        return type == EntityType.CONTRACT;
    }
}

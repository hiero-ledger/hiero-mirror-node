// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.annotation.PersistenceCreator;

/**
 * The contract state change columns the prestate tracer needs. Unlike the entity it is not tracked by the persistence
 * context, which matters since a single transaction may change thousands of slots.
 */
@NullMarked
public record PrestateStateChange(
        long contractId, byte[] slot, byte @Nullable [] valueRead, byte @Nullable [] valueWritten) {

    @PersistenceCreator
    public PrestateStateChange {}

    /**
     * A state change whose written value is not needed and therefore not loaded.
     */
    public PrestateStateChange(final long contractId, final byte[] slot, final byte @Nullable [] valueRead) {
        this(contractId, slot, valueRead, null);
    }
}

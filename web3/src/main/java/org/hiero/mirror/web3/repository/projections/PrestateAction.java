// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import com.hedera.services.stream.proto.ContractAction.ResultDataCase;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The contract action columns the prestate tracer needs, avoiding the load of the potentially large input and result
 * data. The entity IDs are read as plain numbers: a transaction may have thousands of actions, and the tracer only
 * collects the IDs, so resolving each of them to an entity ID would allocate for nothing.
 */
@NullMarked
public record PrestateAction(
        @Nullable Long caller,
        @Nullable Long recipientAccount,
        @Nullable Long recipientContract,
        int callOperationType,
        int callDepth,
        int resultDataType) {

    /**
     * Whether the action reverted or halted, which rolls back every change made by it and by the actions inside it.
     */
    public boolean hasFailed() {
        return resultDataType == ResultDataCase.REVERT_REASON.getNumber()
                || resultDataType == ResultDataCase.ERROR.getNumber();
    }
}

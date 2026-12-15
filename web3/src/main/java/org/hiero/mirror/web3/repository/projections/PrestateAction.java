// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import org.hiero.mirror.common.domain.entity.EntityId;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The contract action columns the prestate tracer needs, avoiding the load of the potentially large input and result
 * data.
 */
@NullMarked
public record PrestateAction(
        @Nullable EntityId caller,
        @Nullable EntityId recipientAccount,
        @Nullable EntityId recipientContract,
        int callOperationType,
        int callDepth) {}

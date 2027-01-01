// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import java.util.List;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The contract result columns the prestate tracer needs, avoiding the load of the call result, bloom, function
 * parameters and failed initcode.
 */
@NullMarked
public record PrestateContractResult(
        @Nullable EntityId payerAccountId,
        @Nullable EntityId senderId,
        @Nullable List<Long> createdContractIds,
        byte @Nullable [] functionResult,
        int transactionResult) {

    public boolean isSuccess() {
        return transactionResult == ResponseCodeEnum.SUCCESS_VALUE;
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.hiero.mirror.web3.viewmodel.ActionTraceRequest.MAX_TRACE_TRANSACTIONS;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.Data;
import org.jspecify.annotations.NullMarked;

/**
 * One {@code debug_traceCallMany} bundle. Transactions run sequentially and keep state changes for later bundles. The
 * request state override stays in place for the whole trace, while the block override applies to this bundle only.
 */
@Data
@NullMarked
public class ActionTraceBundle implements CallBundle {

    /**
     * EVM block context for every transaction of this bundle. The trace completes the block number and time it leaves
     * unset, so it is an instance of its own.
     */
    @NotNull
    @Valid
    private BlockOverride blockOverride = new BlockOverride();

    /** Accepted only so the controller can reject it. State overrides belong on {@link ActionTraceRequest}. */
    private List<StateOverride> stateOverrides = List.of();

    @NotNull
    @Size(min = 1, max = MAX_TRACE_TRANSACTIONS)
    @Valid
    private List<@NotNull ContractCallRequest> transactions = List.of();

    @JsonIgnore
    @Override
    public List<ContractCallRequest> getCalls() {
        return transactions;
    }
}

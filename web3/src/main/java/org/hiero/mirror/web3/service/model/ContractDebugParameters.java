// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.model;

import jakarta.validation.constraints.AssertFalse;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TracerType;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;

@Value
@Builder(toBuilder = true)
@RequiredArgsConstructor
public class ContractDebugParameters implements CallServiceParameters {
    @NotNull
    BlockType block;

    @NotNull
    byte[] callData;

    /**
     * The file holding the init code of a contract create or the call data of an Ethereum transaction, if offloaded. The
     * consensus node code reads it during the replay, and for a contract create appends {@link #callData} to it.
     */
    @Nullable
    EntityId callDataFileId;

    byte[] ethereumData;

    @NotNull
    CallType callType = CallType.ETH_DEBUG_TRACE_TRANSACTION;

    @Positive
    long consensusTimestamp;

    @Positive
    long payerAccountId;

    @PositiveOrZero
    long gas;

    @PositiveOrZero
    long gasPrice;

    @AssertFalse
    boolean isEstimate = false;

    @AssertFalse
    boolean isStatic = false;

    @NotNull
    Address receiver;

    @NotNull
    Address sender;

    @NotNull
    TracerType tracerType = TracerType.OPCODE;

    @PositiveOrZero
    long value;
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.hiero.mirror.web3.viewmodel.ContractCallRequest.STATE_OVERRIDES_MAX_SIZE;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import org.hiero.mirror.web3.convert.BlockTypeSerializer;
import org.jspecify.annotations.NullMarked;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * One {@code debug_traceCallMany} request. A single bundle with one transaction is {@code debug_traceCall}.
 * {@code block}, {@code state_overrides}, and {@code transaction_index} apply to every bundle.
 * {@code state_overrides} is one entry per account. When {@code only_top_call} is true, each transaction returns only
 * its root call and omits nested actions. State changes from earlier bundles stay visible to later bundles.
 */
@Data
@NullMarked
public class ActionTraceRequest {

    /** Maximum transactions across every bundle in one {@code debug_traceCallMany} request. */
    public static final int MAX_TRACE_TRANSACTIONS = 16;

    @JsonSerialize(using = BlockTypeSerializer.class)
    @NotNull
    private BlockType block = BlockType.LATEST;

    @NotNull
    @Size(min = 1, max = MAX_TRACE_TRANSACTIONS)
    @Valid
    private List<@NotNull @Valid ActionTraceBundle> bundles = new ArrayList<>();

    private boolean onlyTopCall;

    @NotNull
    @Size(max = STATE_OVERRIDES_MAX_SIZE)
    private List<@NotNull @Valid StateOverride> stateOverrides = new ArrayList<>();

    /**
     * Position of an EVM transaction inside {@link #block}, ordered by consensus timestamp. {@code 0} starts the
     * simulation at the beginning of the block, before its first EVM transaction. A positive value {@code N} reads
     * state after the Nth EVM transaction and all of its child transactions. {@code -1} and {@code null} start
     * the simulation after every transaction in the block. The timestamp applies to the whole request. Values less
     * than {@code -1} are rejected, and so is any other value than {@code -1} when {@link #block} is {@code latest}.
     */
    @Min(-1)
    private int transactionIndex = -1;
}

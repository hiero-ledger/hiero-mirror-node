// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.rest.model.ActionResponse;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public class ActionContext {

    /**
     * Check the execution deadline every N opcodes while a frame is {@code CODE_EXECUTING}, so a 15M-gas loop cannot
     * ignore {@code api.actions.response.timeout}. Must be a power of two.
     */
    public static final int DEADLINE_CHECK_INTERVAL = 64;

    /**
     * Maximum number of total actions (root + nested) to collect for the whole request. Prevents OOM from complex call
     * graphs. Shared across every transaction; {@link #beginCall()} does not reset it.
     */
    public static final int MAX_ACTIONS = 10_000;

    /**
     * Maximum retained call depth. Each frame adds an object and calls array, so 40 frames fit Jackson's nesting
     * limit of 100. This does not limit EVM execution depth.
     */
    public static final int MAX_DEPTH = 40;

    /** Maximum retained {@code input}, {@code output}, and {@code revertReason} characters for one request. */
    public static final int MAX_RETAINED_BYTES = 4 * 1024 * 1024;

    static final String TRUNCATED_ERROR = "Trace truncated after reaching the configured limit";

    /** The fewest characters a recorded action retains: an empty {@code 0x} input. */
    private static final int MIN_ACTION_CHARS = 2;

    /** One top-level action per transaction, in request order. Nested calls hang off each one's {@code calls}. */
    @Getter
    private final List<ActionResponse> actions = new ArrayList<>();

    /**
     * The most recent action at each call depth of the current transaction. Index {@code 0} is its root, and index
     * {@code d - 1} is the parent of index {@code d}.
     */
    private final @Nullable ActionResponse[] currentByDepth = new ActionResponse[MAX_DEPTH];

    /** Wall-clock time in milliseconds after which the trace stops. */
    private final long deadlineMillis;

    private int executedOpcodes;

    /** The last action recorded for the current transaction, which carries the marker if the trace is truncated. */
    private @Nullable ActionResponse lastAction;

    /** Include only the root action of each transaction in the response. */
    @Getter
    @Setter
    private boolean onlyTopCall;

    /** Characters of {@code input}, {@code output}, and {@code revertReason} kept so far by the whole request. */
    private int retainedBytes;

    @Getter
    @Setter
    private boolean timedOut;

    /** Actions kept so far by the whole request. */
    private int totalActionCount;

    /** Whether the current transaction dropped an action or a payload. {@link #beginCall()} resets it. */
    @Getter
    private boolean truncated;

    /** A trace without a deadline. */
    public ActionContext() {
        this(Long.MAX_VALUE);
    }

    /** A trace that stops once {@link System#currentTimeMillis()} reaches {@code deadlineMillis}. */
    public ActionContext(final long deadlineMillis) {
        this.deadlineMillis = deadlineMillis;
    }

    /**
     * Records a new action at the given call depth. A depth {@code 0} action is the root of its transaction. A deeper
     * action is appended to the {@code calls} of the current action one level up. An action is dropped, and the trace
     * marked truncated, when it does not fit a limit, has no parent, or follows an earlier truncation.
     */
    public void addAction(final ActionResponse action, final int depth) {
        if (depth >= MAX_DEPTH) {
            markTruncated();
            return;
        }
        final var parent = depth == 0 ? null : currentByDepth[depth - 1];
        final int inputLength = textLength(action.getInput());
        if (truncated || totalActionCount >= MAX_ACTIONS || (depth > 0 && parent == null) || !fits(inputLength)) {
            // The frame of a dropped action must not be finalized into the previous action recorded at its depth.
            currentByDepth[depth] = null;
            markTruncated();
            return;
        }

        if (parent == null) {
            actions.add(action);
        } else {
            parent.addCallsItem(action);
        }
        currentByDepth[depth] = action;
        lastAction = action;
        retainedBytes += inputLength;
        totalActionCount++;
    }

    /**
     * Starts the next transaction. Its actions form a new tree, and it can be truncated on its own. The action count
     * and the retained characters carry over, because their limits apply to the whole request.
     */
    public void beginCall() {
        Arrays.fill(currentByDepth, null);
        lastAction = null;
        truncated = false;
    }

    /**
     * Reports the gas limit and the gas charged for the whole transaction on its root action, as Geth does. Until then
     * the root holds the gas of its frame, which leaves out the intrinsic gas.
     */
    public void endCall(final long gasLimit, final long gasUsed) {
        final var root = currentByDepth[0];
        if (root != null) {
            root.gas(gasLimit).gasUsed(gasUsed);
        }
    }

    /**
     * Records a transaction that failed before the EVM ran, so no frame was traced: {@code action} becomes its root. A
     * root that is already recorded keeps its own values, and gets the error when it has none.
     */
    public void failCall(final ActionResponse action) {
        final var root = currentByDepth[0];
        if (root == null) {
            addAction(action, 0);
            return;
        }
        if (root.getError() == null) {
            root.error(action.getError());
        }
    }

    /**
     * Writes the result of a finished frame on the current action at {@code depth}. The output and revert reason are
     * left out when they do not fit the character limit, and a truncation marker on the action is kept.
     */
    public void finalizeAction(
            final int depth,
            final @Nullable String error,
            final long gasUsed,
            final @Nullable String output,
            final @Nullable String revertReason) {
        final var action = getCurrentAction(depth);
        if (action == null) {
            return;
        }
        action.gasUsed(gasUsed);
        if (charge(textLength(output) + textLength(revertReason))) {
            action.output(output).revertReason(revertReason);
        }
        if (!TRUNCATED_ERROR.equals(action.getError())) {
            action.error(error);
        }
    }

    /** Returns the current action at {@code depth}, or {@code null} if none has been recorded. */
    public @Nullable ActionResponse getCurrentAction(final int depth) {
        return depth >= 0 && depth < MAX_DEPTH ? currentByDepth[depth] : null;
    }

    /** Returns the gas of the current action at {@code depth}, or {@code 0} if it has none. */
    public long getCurrentGas(final int depth) {
        final var action = getCurrentAction(depth);
        final var gas = action == null ? null : action.getGas();
        return gas == null ? 0L : gas;
    }

    public boolean hasActionAt(final int depth) {
        return getCurrentAction(depth) != null;
    }

    /**
     * Hex-encodes {@code bytes} when the result fits the remaining character budget. Otherwise marks the trace
     * truncated and returns null without allocating the hex string.
     */
    public @Nullable String hexWithinBudget(final @Nullable Bytes bytes) {
        if (bytes == null) {
            return null;
        }
        // The 0x prefix plus two hex digits for each byte.
        if (!fits(2L + 2L * bytes.size())) {
            markTruncated();
            return null;
        }
        return bytes.toHexString();
    }

    public boolean isDeadlineExceeded() {
        return System.currentTimeMillis() >= deadlineMillis;
    }

    /**
     * {@code true} once the request has no room for another action. Unlike {@link #isTruncated()} it never resets, so
     * running the transactions that follow could record nothing.
     */
    public boolean isExhausted() {
        return totalActionCount >= MAX_ACTIONS || !fits(MIN_ACTION_CHARS);
    }

    /**
     * Replaces the gas used of the current action at {@code depth}, which was already finalized. Its output, error and
     * the character budget stay as they are.
     */
    public void refreshGasUsed(final int depth, final long gasUsed) {
        final var action = getCurrentAction(depth);
        if (action != null) {
            action.gasUsed(gasUsed);
        }
    }

    /** {@code true} every {@link #DEADLINE_CHECK_INTERVAL} opcodes so the tracer can halt a tight loop. */
    public boolean shouldCheckDeadline() {
        return (++executedOpcodes & (DEADLINE_CHECK_INTERVAL - 1)) == 0;
    }

    /** Records a transaction that was not run because the request has no room left for its actions. */
    public void skipCall() {
        beginCall();
        markTruncated();
    }

    /** Takes {@code chars} from the character budget, or marks the trace truncated when they do not fit. */
    private boolean charge(final int chars) {
        if (!fits(chars)) {
            markTruncated();
            return false;
        }
        retainedBytes += chars;
        return true;
    }

    private boolean fits(final long chars) {
        return retainedBytes + chars <= MAX_RETAINED_BYTES;
    }

    /** Puts the truncation marker on the last action of the transaction, or on a new root when it has none yet. */
    private void markTruncated() {
        if (truncated) {
            return;
        }
        truncated = true;
        var marked = lastAction;
        if (marked == null) {
            marked = new ActionResponse();
            actions.add(marked);
            currentByDepth[0] = marked;
            lastAction = marked;
        }
        marked.error(TRUNCATED_ERROR);
    }

    private static int textLength(final @Nullable String value) {
        return value == null ? 0 : value.length();
    }
}

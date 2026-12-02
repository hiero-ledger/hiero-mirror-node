// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.rest.model.SimulateLog;
import org.jspecify.annotations.NullMarked;

@Getter
@NullMarked
@RequiredArgsConstructor
public final class SimulateContext {

    private final boolean traceTransfers;

    /** For each currently open frame, innermost on top, the number of its logs that are already in {@link #logs}. */
    private final Deque<Integer> frameLogCounts = new ArrayDeque<>();

    /** Index into {@link #logs} where each currently open frame's logs begin, innermost on top. */
    private final Deque<Integer> logSnapshots = new ArrayDeque<>();

    /** Logs of the current call, in the order they were emitted. The call's result takes the list. */
    private List<SimulateLog> logs = new ArrayList<>();

    public void startCall() {
        frameLogCounts.clear();
        logSnapshots.clear();
        logs = new ArrayList<>();
    }
}

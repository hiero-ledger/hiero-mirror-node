// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.common;

import com.google.common.primitives.Longs;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import org.apache.tuweni.bytes.Bytes32;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.SignatureUtils;
import org.hiero.mirror.web3.state.Utils;
import org.hyperledger.besu.datatypes.Log;
import org.jspecify.annotations.NullMarked;

@Getter
@NullMarked
public final class SimulateContext {

    /** The selected block the simulated blocks follow. */
    private final RecordFile anchor;

    @Getter(AccessLevel.NONE)
    private final byte[] anchorHash;

    /** For each currently open frame, innermost on top, the number of its logs that are already in {@link #logs}. */
    private final Deque<Integer> frameLogCounts = new ArrayDeque<>();

    /** Index into {@link #logs} where each currently open frame's logs begin, innermost on top. */
    private final Deque<Integer> logSnapshots = new ArrayDeque<>();

    /** Logs of the current call, in the order they were emitted. */
    private final List<Log> logs = new ArrayList<>();

    private final boolean traceTransfers;

    public SimulateContext(final RecordFile anchor, final boolean traceTransfers) {
        this.anchor = anchor;
        this.anchorHash = Utils.toBlockHash(anchor).toArrayUnsafe();
        this.traceTransfers = traceTransfers;
    }

    /**
     * The synthetic hash of a simulated block, derived from the anchor block's hash. Every block number above the
     * anchor has one, including the numbers skipped between two simulated blocks.
     */
    public Bytes32 blockHash(final long blockNumber) {
        final var numberBytes = Longs.toByteArray(blockNumber);
        final var concatenated = com.google.common.primitives.Bytes.concat(anchorHash, numberBytes);
        return Bytes32.wrap(SignatureUtils.keccak256(concatenated));
    }

    public boolean isSimulatedBlock(final long blockNumber) {
        return blockNumber > anchor.getIndex();
    }

    public void startCall() {
        frameLogCounts.clear();
        logSnapshots.clear();
        logs.clear();
    }
}

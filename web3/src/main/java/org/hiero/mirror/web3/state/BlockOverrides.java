// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import java.util.ArrayList;
import java.util.List;
import lombok.experimental.UtilityClass;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.jspecify.annotations.NullMarked;

/**
 * Resolves the {@code block_override} of each block of a request that executes several blocks, such as
 * {@code eth_simulateV1}. The first block is the anchor block unless overridden, and each later block follows the previous
 * one by default. Overridden block numbers and times must increase, as HIP-1485 requires.
 */
@NullMarked
@UtilityClass
public class BlockOverrides {

    // A later block follows the previous one by the network's block interval, unless its block_override sets the time.
    static final long BLOCK_INTERVAL_SECONDS = 2L;

    public static List<BlockOverride> resolve(final List<BlockOverride> overrides, final RecordFile anchor) {
        final var resolved = new ArrayList<BlockOverride>(overrides.size());
        final long anchorTime = anchor.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        long previousNumber = 0L;
        long previousTime = 0L;
        for (final var override : overrides) {
            final BlockOverride blockOverride;
            if (resolved.isEmpty()) {
                blockOverride = override;
            } else {
                if (override.blockNumber() != null && override.blockNumber() <= previousNumber) {
                    throw new InvalidParametersException(
                            "block_override.block_number must be greater than the previous block's");
                }
                if (override.time() != null && override.time() <= previousTime) {
                    throw new InvalidParametersException(
                            "block_override.time must be greater than the previous block's");
                }
                blockOverride = BlockOverride.builder()
                        .baseFeePerGas(override.baseFeePerGas())
                        .blobBaseFee(override.blobBaseFee())
                        .blockNumber(override.blockNumber() != null ? override.blockNumber() : previousNumber + 1)
                        .feeRecipient(override.feeRecipient())
                        .gasLimit(override.gasLimit())
                        .prevRandao(override.prevRandao())
                        .time(override.time() != null ? override.time() : previousTime + BLOCK_INTERVAL_SECONDS)
                        .build();
            }
            previousNumber = blockOverride.blockNumber() != null ? blockOverride.blockNumber() : anchor.getIndex();
            previousTime = blockOverride.time() != null ? blockOverride.time() : anchorTime;
            resolved.add(blockOverride);
        }
        return resolved;
    }
}

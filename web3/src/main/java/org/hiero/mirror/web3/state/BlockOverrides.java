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
 * {@code eth_simulateV1}. The blocks follow the selected block: each one is the next block number, one block interval
 * later, unless its override sets them. Block numbers and times must increase, and a block number can be at most
 * {@link #MAX_BLOCK_SPAN} blocks ahead of the selected block.
 */
@NullMarked
@UtilityClass
public class BlockOverrides {

    // The number of blocks a request can simulate ahead of the selected block, as in Ethereum clients.
    static final long MAX_BLOCK_SPAN = 256L;
    // A block follows the previous one by the network's block interval, unless its block_override sets the time.
    static final long BLOCK_INTERVAL_SECONDS = 2L;

    public static List<BlockOverride> resolve(final List<BlockOverride> overrides, final RecordFile anchor) {
        final var resolved = new ArrayList<BlockOverride>(overrides.size());
        long previousNumber = anchor.getIndex();
        long previousTime = anchor.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        for (final var override : overrides) {
            final long number = override.blockNumber() != null ? override.blockNumber() : previousNumber + 1;
            final long time = override.time() != null ? override.time() : previousTime + BLOCK_INTERVAL_SECONDS;
            if (number <= previousNumber) {
                throw new InvalidParametersException(
                        "block_override.block_number must be greater than the previous block's");
            }
            if (time <= previousTime) {
                throw new InvalidParametersException("block_override.time must be greater than the previous block's");
            }
            if (number - anchor.getIndex() > MAX_BLOCK_SPAN) {
                throw new InvalidParametersException(
                        "block_override.block_number is too far ahead of the selected block");
            }
            resolved.add(BlockOverride.builder()
                    .baseFeePerGas(override.baseFeePerGas())
                    .blobBaseFee(override.blobBaseFee())
                    .blockNumber(number)
                    .feeRecipient(override.feeRecipient())
                    .gasLimit(override.gasLimit())
                    .prevRandao(override.prevRandao())
                    .time(time)
                    .build());
            previousNumber = number;
            previousTime = time;
        }
        return resolved;
    }
}

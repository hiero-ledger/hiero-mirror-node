// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.hiero.mirror.web3.viewmodel.ContractCallRequest.ADDRESS_LENGTH;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.math.LongMath;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import org.apache.tuweni.bytes.Bytes32;
import org.apache.tuweni.units.bigints.UInt256;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.validation.Hex;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.validation.annotation.Validated;

/**
 * EVM block context override. Every field is optional, and an omitted field keeps the value of the bound record file or
 * the message frame. Every field except {@code fee_recipient} is a decimal long. {@code fee_recipient} is a 20-byte EVM
 * address. JSON names are snake_case through the global {@code spring.jackson.property-naming-strategy}.
 * {@code block_number} and {@code time} flow through the block state singletons, so the frame's block values and
 * {@code BLOCKHASH} see them too. The other fields are read by the mirror node opcode overrides.
 */
@AllArgsConstructor
@Builder(toBuilder = true)
@Data
@Accessors(fluent = true)
@JsonAutoDetect(fieldVisibility = Visibility.ANY)
@NoArgsConstructor
@NullMarked
@Validated
public class BlockOverride {

    public static final BlockOverride EMPTY = BlockOverride.builder().build();

    // The number of blocks a request can simulate ahead of the selected block, as in Ethereum clients.
    static final long MAX_BLOCK_SPAN = 256L;

    /** EVM {@code block.basefee} in weibar per gas. */
    private @Nullable @PositiveOrZero Long baseFeePerGas;

    /** EVM {@code block.blobbasefee} in weibar per blob gas. */
    private @Nullable @Positive Long blobBaseFee;

    /** EVM {@code block.number}. Also moves the range {@code BLOCKHASH} checks. */
    private @Nullable @PositiveOrZero Long blockNumber;

    /** EVM {@code block.coinbase}. Defaults to the network fee collection account. */
    @Hex(minLength = ADDRESS_LENGTH, maxLength = ADDRESS_LENGTH)
    private @Nullable String feeRecipient;

    /** EVM {@code block.gaslimit}. */
    private @Nullable @Positive Long gasLimit;

    /** Value returned by {@code PREVRANDAO}, zero-extended to 32 bytes. */
    private @Nullable @PositiveOrZero Long prevRandao;

    /** EVM {@code block.timestamp} in Unix seconds. */
    private @Nullable @PositiveOrZero Long time;

    /** EVM {@code block.timestamp} of a block that is not overridden, in Unix seconds. */
    public static long anchorTime(final RecordFile anchor) {
        return anchor.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
    }

    /** Value returned by {@code COINBASE}, or null to keep the frame value. */
    public @Nullable Address feeRecipientAddress() {
        return feeRecipient == null || feeRecipient.isBlank() ? null : Address.fromHexString(feeRecipient.trim());
    }

    /**
     * Completes the override of a block that follows the block numbered {@code previousNumber} at {@code previousTime}
     * Unix seconds. An unset block number is the next one, and an unset time is one {@code blockPeriod} later for every
     * block number it advances, at least one second. With {@code validate}, as HIP-1485 requires of simulated blocks,
     * block numbers and times must increase, and a block number can be at most {@link #MAX_BLOCK_SPAN} blocks ahead of
     * the selected block numbered {@code anchorNumber}. Without it, a set block number and time apply as given, and
     * an unset one that would pass {@link Long#MAX_VALUE} stays at it.
     */
    public void initialize(
            final long anchorNumber,
            final long previousNumber,
            final long previousTime,
            final Duration blockPeriod,
            final boolean validate) {
        if (validate && blockNumber != null && blockNumber <= previousNumber) {
            throw new InvalidParametersException(
                    "block_override.block_number must be greater than the previous block's");
        }
        if (validate && time != null && time <= previousTime) {
            throw new InvalidParametersException("block_override.time must be greater than the previous block's");
        }

        final long period = Math.max(1L, blockPeriod.toSeconds());
        try {
            if (blockNumber == null) {
                blockNumber = Math.addExact(previousNumber, 1L);
            }
            if (time == null) {
                final long blocks = Math.max(1L, blockNumber - previousNumber);
                time = Math.addExact(previousTime, Math.multiplyExact(blocks, period));
            }
        } catch (final ArithmeticException _) {
            if (validate) {
                throw new InvalidParametersException("block_override.block_number or time is out of range");
            }
            // A trace takes any block number and time, so what follows the largest ones stays at the largest value.
            if (blockNumber == null) {
                blockNumber = Long.MAX_VALUE;
            }
            if (time == null) {
                final long blocks = Math.max(1L, blockNumber - previousNumber);
                time = LongMath.saturatedAdd(previousTime, LongMath.saturatedMultiply(blocks, period));
            }
        }

        if (validate && blockNumber - anchorNumber > MAX_BLOCK_SPAN) {
            throw new InvalidParametersException("block_override.block_number is too far ahead of the selected block");
        }
    }

    @JsonIgnore
    public boolean isEmpty() {
        return equals(EMPTY);
    }

    /** Value returned by {@code PREVRANDAO}, or null to keep the frame value. */
    public @Nullable Bytes32 prevRandaoBytes() {
        return prevRandao == null ? null : UInt256.valueOf(prevRandao);
    }

    /** EVM {@code block.timestamp} in nanoseconds since epoch, or null to keep the record file value. */
    public @Nullable Long timeNanos() {
        return time == null ? null : DomainUtils.convertToNanosMax(time, 0L);
    }
}

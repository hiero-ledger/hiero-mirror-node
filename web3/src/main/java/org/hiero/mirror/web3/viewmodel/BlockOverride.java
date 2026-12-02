// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import static org.hiero.mirror.web3.viewmodel.ContractCallRequest.ADDRESS_LENGTH;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Objects;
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

    /** Value returned by {@code COINBASE}, or null to keep the frame value. */
    public @Nullable Address feeRecipientAddress() {
        return feeRecipient == null || feeRecipient.isBlank() ? null : Address.fromHexString(feeRecipient.trim());
    }

    /**
     * Completes the override of a simulated block that follows {@code previous}, or the selected {@code anchor} block
     * for the first one. The block is the next block number, one anchor block interval later, unless overridden.
     * Overridden block numbers and times must increase, and a block number can be at most {@link #MAX_BLOCK_SPAN}
     * blocks ahead of the selected block, as HIP-1485 requires.
     */
    public void initialize(final RecordFile anchor, final @Nullable BlockOverride previous) {
        final long previousNumber = previous != null ? Objects.requireNonNull(previous.blockNumber) : anchor.getIndex();
        final long previousTime = previous != null
                ? Objects.requireNonNull(previous.time)
                : anchor.getConsensusStart() / DomainUtils.NANOS_PER_SECOND;
        if (blockNumber == null) {
            blockNumber = previousNumber + 1;
        } else if (blockNumber <= previousNumber) {
            throw new InvalidParametersException(
                    "block_override.block_number must be greater than the previous block's");
        }
        if (time == null) {
            time = previousTime + blockInterval(anchor);
        } else if (time <= previousTime) {
            throw new InvalidParametersException("block_override.time must be greater than the previous block's");
        }
        if (blockNumber - anchor.getIndex() > MAX_BLOCK_SPAN) {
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

    // The anchor block's duration in whole seconds, and at least one so that block times increase.
    private static long blockInterval(final RecordFile anchor) {
        final long duration = anchor.getConsensusEnd() - anchor.getConsensusStart();
        return Math.max(1L, (duration + DomainUtils.NANOS_PER_SECOND / 2) / DomainUtils.NANOS_PER_SECOND);
    }
}

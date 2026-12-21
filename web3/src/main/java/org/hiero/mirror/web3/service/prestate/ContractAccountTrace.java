// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Arrays;
import java.util.HexFormat;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * The trace of a contract that reports its runtime bytecode. The bytecode is kept as bytes and hex encoded straight
 * into the response when the trace is serialized. Holding it as a hex string instead would allocate four times the
 * size of the bytecode on every request: twice to build the string and its characters take up twice the bytes.
 */
@NullMarked
final class ContractAccountTrace extends PrestateAccountTrace {

    private byte @Nullable [] bytecode;

    @Override
    public boolean equals(final @Nullable Object other) {
        return super.equals(other)
                && other instanceof ContractAccountTrace trace
                && Arrays.equals(bytecode, trace.bytecode);
    }

    /**
     * The hex encoded bytecode for callers other than the serializer, which writes {@link #getBytecode()} instead.
     */
    @JsonIgnore
    @Override
    public @Nullable String getCode() {
        return bytecode != null ? HEX_PREFIX + HexFormat.of().formatHex(bytecode) : super.getCode();
    }

    @Override
    public int hashCode() {
        return 31 * super.hashCode() + Arrays.hashCode(bytecode);
    }

    @JsonProperty(JSON_PROPERTY_CODE)
    @JsonSerialize(using = HexBytesSerializer.class)
    byte @Nullable [] getBytecode() {
        return bytecode;
    }

    void setBytecode(final byte[] bytecode) {
        this.bytecode = bytecode;
    }
}

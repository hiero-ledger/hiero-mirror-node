// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.model;

import static org.hiero.mirror.web3.convert.BytesDecoder.hexToBytes;

import java.util.List;
import lombok.Builder;
import lombok.Value;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TracerType;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hyperledger.besu.datatypes.Address;

@Value
@Builder
public class ContractExecutionParameters implements CallServiceParameters {
    private final BlockType block;

    @Builder.Default
    private final BlockOverride blockOverride = BlockOverride.EMPTY;

    private final byte[] callData;
    private final CallType callType;
    private final long gas;
    private final long gasPrice;
    private final boolean isEstimate;
    private final boolean isStatic;
    private final Address receiver;
    private final Address sender;

    @Builder.Default
    private final List<StateOverride> stateOverrides = List.of();

    private final TracerType tracerType = TracerType.OPERATION;
    private final long value;

    public static ContractExecutionParameters from(
            final ContractCallRequest request, final BlockType block, final CallType callType) {
        return builderOf(request, block, callType)
                .blockOverride(request.getBlockOverride())
                .isEstimate(callType == CallType.ETH_ESTIMATE_GAS)
                .stateOverrides(request.getStateOverrides())
                .build();
    }

    /**
     * Converts one transaction of an already validated trace request. {@code block} and {@code blockOverride} are
     * separate because a trace runs every transaction in the request block with the block override of its bundle.
     */
    public static ContractExecutionParameters ofTrace(
            final ContractCallRequest request, final BlockType block, final BlockOverride blockOverride) {
        return builderOf(request, block, CallType.ETH_DEBUG_TRACE_CALL)
                .blockOverride(blockOverride)
                .build();
    }

    @Override
    public byte[] getEthereumData() {
        throw new UnsupportedOperationException("getEthereumData");
    }

    /**
     * The fields every call takes from the request. A missing {@code from} is the zero address, an empty {@code to} is
     * a contract create sent to the zero address, and missing {@code data} is empty call data.
     */
    private static ContractExecutionParametersBuilder builderOf(
            final ContractCallRequest request, final BlockType block, final CallType callType) {
        final var from = request.getFrom();
        final var to = request.getTo();
        return builder()
                .block(block)
                .callData(hexToBytes(request.getData()))
                .callType(callType)
                .gas(request.getGas())
                .gasPrice(request.getGasPrice())
                .receiver(to == null || to.isEmpty() ? Address.ZERO : Address.fromHexString(to))
                .sender(from == null ? Address.ZERO : Address.fromHexString(from))
                .value(request.getValue());
    }
}

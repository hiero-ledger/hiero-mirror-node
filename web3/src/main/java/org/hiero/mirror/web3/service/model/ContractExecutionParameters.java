// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.model;

import static org.hiero.mirror.web3.convert.BytesDecoder.hexToBytes;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_CALL;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_ESTIMATE_GAS;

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
        // An empty "to" is a contract create, sent to the zero address.
        final var to = request.getTo();
        final var receiver = to == null || to.isEmpty() ? Address.ZERO : Address.fromHexString(to);
        final var sender = request.getFrom() != null ? Address.fromHexString(request.getFrom()) : Address.ZERO;
        return ContractExecutionParameters.builder()
                .block(block)
                .blockOverride(request.getBlockOverride())
                .callData(hexToBytes(request.getData()))
                .callType(callType)
                .gas(request.getGas())
                .gasPrice(request.getGasPrice())
                .isEstimate(callType == CallType.ETH_ESTIMATE_GAS)
                .isStatic(false)
                .receiver(receiver)
                .sender(sender)
                .stateOverrides(request.getStateOverrides())
                .value(request.getValue())
                .build();
    }

    @Override
    public byte[] getEthereumData() {
        throw new UnsupportedOperationException("getEthereumData");
    }

    /**
     * Converts an already validated request. {@code block} and {@code blockOverride} are separate because a trace runs
     * every transaction in the request block with the block override of its bundle. A missing {@code from} or
     * {@code to} is the zero address, and missing {@code data} is empty call data.
     */
    public static ContractExecutionParameters of(
            final ContractCallRequest request, final BlockType block, final BlockOverride blockOverride) {
        final var from = request.getFrom();
        final var to = request.getTo();
        return builder()
                .block(block)
                .blockOverride(blockOverride)
                .callData(hexToBytes(request.getData()))
                .callType(request.isEstimate() ? ETH_ESTIMATE_GAS : ETH_CALL)
                .gas(request.getGas())
                .gasPrice(request.getGasPrice())
                .isEstimate(request.isEstimate())
                .receiver(to == null || to.isEmpty() ? Address.ZERO : Address.fromHexString(to))
                .sender(from == null ? Address.ZERO : Address.fromHexString(from))
                .stateOverrides(request.getStateOverrides())
                .value(request.getValue())
                .build();
    }
}

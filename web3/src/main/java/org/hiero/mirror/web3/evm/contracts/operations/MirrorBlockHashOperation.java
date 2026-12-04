// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.operations;

import jakarta.inject.Named;
import java.util.Objects;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.apache.tuweni.units.bigints.UInt256;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.service.RecordFileService;
import org.hiero.mirror.web3.state.Utils;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hyperledger.besu.datatypes.Hash;
import org.hyperledger.besu.evm.EVM;
import org.hyperledger.besu.evm.frame.BlockValues;
import org.hyperledger.besu.evm.frame.ExceptionalHaltReason;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.hyperledger.besu.evm.gascalculator.GasCalculator;
import org.hyperledger.besu.evm.operation.BlockHashOperation;

/**
 * Custom version of the Besu's BlockHashOperation class. The difference is that the latest block value can be
 * returned as well, in addition to the standard 256-block lookback window.
 */
@Named
class MirrorBlockHashOperation extends BlockHashOperation {

    private final EvmProperties evmProperties;
    private final RecordFileService recordFileService;

    /**
     * Instantiates a new Block hash operation.
     *
     * @param gasCalculator the gas calculator
     */
    MirrorBlockHashOperation(
            GasCalculator gasCalculator, EvmProperties evmProperties, RecordFileService recordFileService) {
        super(gasCalculator);
        this.evmProperties = evmProperties;
        this.recordFileService = recordFileService;
    }

    @Override
    public OperationResult execute(final MessageFrame frame, final EVM evm) {
        final long cost = gasCalculator().getBlockHashOperationGasCost();
        if (frame.getRemainingGas() < cost) {
            return new OperationResult(cost, ExceptionalHaltReason.INSUFFICIENT_GAS);
        }

        final Bytes blockArg = frame.popStackItem().trimLeadingZeros();
        // Short-circuit if value is unreasonably large
        if (blockArg.size() > 8) {
            frame.pushStackItem(UInt256.ZERO);
            return new OperationResult(cost, null);
        }

        final long soughtBlock = blockArg.toLong();
        final BlockValues blockValues = frame.getBlockValues();
        final long currentBlockNumber = blockValues.getNumber();

        if (soughtBlock < 0
                || currentBlockNumber <= 0
                || soughtBlock > currentBlockNumber
                || soughtBlock < currentBlockNumber - evmProperties.getBlockHashWindow()) {
            frame.pushStackItem(Bytes32.ZERO);
        } else if (isSimulatedBlock(soughtBlock)) {
            // Simulated blocks are not in the database.
            frame.pushStackItem(Objects.requireNonNull(ContractCallContext.get().getSimulateContext())
                    .blockHash(soughtBlock));
        } else if (currentBlockNumber == soughtBlock) {
            final var latestBlock = ContractCallContext.get().getRecordFile();
            final var blockHash = Utils.toBlockHash(latestBlock);
            frame.pushStackItem(blockHash.getBytes());
        } else {
            final Hash blockHash = getBlockHash(soughtBlock);
            frame.pushStackItem(blockHash.getBytes());
        }

        return new OperationResult(cost, null);
    }

    private static boolean isSimulatedBlock(final long blockNumber) {
        final var simulateContext = ContractCallContext.get().getSimulateContext();
        return simulateContext != null && simulateContext.isSimulatedBlock(blockNumber);
    }

    private Hash getBlockHash(long blockNumber) {
        final var earliest = recordFileService.findByBlockType(BlockType.EARLIEST);
        if (earliest.isEmpty() || blockNumber < earliest.get().getIndex()) {
            return Hash.ZERO;
        }

        final var missingBlockIndexes = ContractCallContext.get().getMissingBlockIndexes();
        if (missingBlockIndexes.contains(blockNumber)) {
            return Hash.ZERO;
        }

        final var recordFile = recordFileService.findByIndex(blockNumber);
        if (recordFile.isEmpty()) {
            missingBlockIndexes.add(blockNumber);
            return Hash.ZERO;
        }

        return Utils.toBlockHash(recordFile.get());
    }
}

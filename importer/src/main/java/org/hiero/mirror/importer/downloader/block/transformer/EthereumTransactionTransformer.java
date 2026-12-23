// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.EthereumOutput;
import com.hederahashgraph.api.proto.java.EvmTransactionResult;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.BlockTransaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;

@Named
final class EthereumTransactionTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.ETHEREUMTRANSACTION;
    }

    @Override
    protected EvmTransactionInfo getEvmTransactionInfo(final BlockTransaction blockTransaction) {
        final var ethereumOutput = blockTransaction.getTransactionOutput(EthereumOutput.class);
        if (ethereumOutput == null) {
            return null;
        }

        var transactionResultCase = ethereumOutput.getTransactionResultCase();
        return switch (transactionResultCase) {
            case EVM_CALL_TRANSACTION_RESULT ->
                EvmTransactionInfo.ofContractCall(ethereumOutput.getEvmCallTransactionResult());
            case EVM_CREATE_TRANSACTION_RESULT ->
                EvmTransactionInfo.ofContractCreate(ethereumOutput.getEvmCreateTransactionResult());
            default -> {
                log.warn(
                        "Unhandled transaction result case {} in EthereumOutput at {}",
                        transactionResultCase,
                        blockTransaction.getConsensusTimestamp());
                yield null;
            }
        };
    }

    @Override
    protected boolean hasReceiptContractId(
            final BlockTransaction blockTransaction, final EvmTransactionResult evmTransactionResult) {
        return evmTransactionResult.getGasUsed() > 0;
    }
}

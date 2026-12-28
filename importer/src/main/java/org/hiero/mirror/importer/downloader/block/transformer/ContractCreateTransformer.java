// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.CreateContractOutput;
import com.hederahashgraph.api.proto.java.EvmTransactionResult;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.BlockTransaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;

@Named
final class ContractCreateTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.CONTRACTCREATEINSTANCE;
    }

    @Override
    protected EvmTransactionInfo getEvmTransactionInfo(final BlockTransaction blockTransaction) {
        final var createContractOutput = blockTransaction.getTransactionOutput(CreateContractOutput.class);
        if (createContractOutput == null) {
            return null;
        }

        if (!createContractOutput.hasEvmTransactionResult()) {
            log.warn(
                    "CreateContractOutput has no EvmTransactionResult at {}", blockTransaction.getConsensusTimestamp());
            return null;
        }

        return EvmTransactionInfo.ofContractCreate(createContractOutput.getEvmTransactionResult());
    }

    @Override
    protected boolean hasReceiptContractId(
            final BlockTransaction blockTransaction, final EvmTransactionResult evmTransactionResult) {
        return true;
    }
}

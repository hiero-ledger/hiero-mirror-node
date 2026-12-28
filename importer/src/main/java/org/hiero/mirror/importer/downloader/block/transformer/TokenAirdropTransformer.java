// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.TokenAirdropOutput;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.TransactionType;

@Named
final class TokenAirdropTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.TOKENAIRDROP;
    }

    @Override
    protected void doTransform(final BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()) {
            return;
        }

        final var tokenAirdropOutput = blockTransaction.getTransactionOutput(TokenAirdropOutput.class);
        if (tokenAirdropOutput == null
                || tokenAirdropOutput.getNewPendingAirdropsList().isEmpty()) {
            return;
        }

        blockTransactionTransformation
                .recordItemBuilder()
                .transactionRecordBuilder()
                .addAllNewPendingAirdrops(tokenAirdropOutput.getNewPendingAirdropsList());
    }
}

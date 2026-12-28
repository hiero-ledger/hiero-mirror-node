// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.importer.util.Utility;

@Named
final class ConsensusCreateTopicTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.CONSENSUSCREATETOPIC;
    }

    @Override
    protected void doTransform(final BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()) {
            return;
        }

        final var newTopicId = blockTransaction.getStateChangeContext().getNewTopicId();
        if (newTopicId == null) {
            Utility.handleRecoverableError(
                    "No new topic id for ConsensusCreateTopicTransaction at {}",
                    blockTransaction.getConsensusTimestamp());
            return;
        }

        blockTransactionTransformation
                .recordItemBuilder()
                .transactionRecordBuilder()
                .getReceiptBuilder()
                .setTopicID(newTopicId);
    }
}

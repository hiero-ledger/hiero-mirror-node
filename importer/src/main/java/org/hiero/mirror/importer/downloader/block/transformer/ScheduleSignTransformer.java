// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.SignScheduleOutput;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.TransactionType;

@Named
final class ScheduleSignTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.SCHEDULESIGN;
    }

    @Override
    protected void doTransform(final BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()) {
            return;
        }

        final var signScheduleOutput = blockTransaction.getTransactionOutput(SignScheduleOutput.class);
        if (signScheduleOutput == null || !signScheduleOutput.hasScheduledTransactionId()) {
            return;
        }

        blockTransactionTransformation
                .recordItemBuilder()
                .transactionRecordBuilder()
                .getReceiptBuilder()
                .setScheduledTransactionID(signScheduleOutput.getScheduledTransactionId());
    }
}

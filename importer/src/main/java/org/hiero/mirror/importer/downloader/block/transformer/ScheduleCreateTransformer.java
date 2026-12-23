// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.IDENTICAL_SCHEDULE_ALREADY_CREATED;

import com.hedera.hapi.block.stream.output.protoc.CreateScheduleOutput;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.importer.util.Utility;

@Named
final class ScheduleCreateTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.SCHEDULECREATE;
    }

    @Override
    protected void doTransform(final BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()
                && blockTransaction.getTransactionResult().getStatus() != IDENTICAL_SCHEDULE_ALREADY_CREATED) {
            return;
        }

        final var createScheduleOutput = blockTransaction.getTransactionOutput(CreateScheduleOutput.class);
        if (createScheduleOutput == null) {
            Utility.handleRecoverableError(
                    "Missing CreateScheduleOutput transaction output at {}", blockTransaction.getConsensusTimestamp());
            return;
        }

        var receiptBuilder = blockTransactionTransformation
                .recordItemBuilder()
                .transactionRecordBuilder()
                .getReceiptBuilder();
        receiptBuilder.setScheduleID(createScheduleOutput.getScheduleId());
        if (createScheduleOutput.hasScheduledTransactionId()) {
            receiptBuilder.setScheduledTransactionID(createScheduleOutput.getScheduledTransactionId());
        }
    }
}

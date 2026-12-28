// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.transformer;

import com.hedera.hapi.block.stream.output.protoc.UtilPrngOutput;
import jakarta.inject.Named;
import lombok.CustomLog;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.importer.util.Utility;

@CustomLog
@Named
final class UtilPrngTransformer extends AbstractBlockTransactionTransformer {

    @Override
    public TransactionType getType() {
        return TransactionType.UTILPRNG;
    }

    @Override
    protected void doTransform(final BlockTransactionTransformation blockTransactionTransformation) {
        var blockTransaction = blockTransactionTransformation.blockTransaction();
        if (!blockTransaction.isSuccessful()) {
            return;
        }

        final var utilPrngOutput = blockTransaction.getTransactionOutput(UtilPrngOutput.class);
        if (utilPrngOutput == null) {
            Utility.handleRecoverableError("Missing UtilPrngOutput at {}", blockTransaction.getConsensusTimestamp());
            return;
        }

        final var recordBuilder =
                blockTransactionTransformation.recordItemBuilder().transactionRecordBuilder();
        switch (utilPrngOutput.getEntropyCase()) {
            case PRNG_NUMBER -> recordBuilder.setPrngNumber(utilPrngOutput.getPrngNumber());
            case PRNG_BYTES -> recordBuilder.setPrngBytes(utilPrngOutput.getPrngBytes());
            default ->
                log.warn(
                        "Unhandled entropy case {} for transaction at {}",
                        utilPrngOutput.getEntropyCase(),
                        blockTransaction.getConsensusTimestamp());
        }
    }
}

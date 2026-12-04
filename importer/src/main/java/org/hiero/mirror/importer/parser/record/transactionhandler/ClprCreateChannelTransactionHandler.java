// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import com.google.common.collect.Range;
import jakarta.inject.Named;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.domain.EntityIdService;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;

@Named
@RequiredArgsConstructor
final class ClprCreateChannelTransactionHandler extends AbstractTransactionHandler {

    private final EntityIdService entityIdService;
    private final EntityListener entityListener;

    @Override
    public EntityId getEntity(RecordItem recordItem) {
        final var contractId =
                recordItem.getTransactionBody().getClprCreateChannel().getVerifierContract();
        // A failed transaction can name a non-existent contract, which is expected and not worth a recoverable error
        return entityIdService.lookup(contractId, recordItem.isSuccessful()).orElse(EntityId.EMPTY);
    }

    @Override
    public TransactionType getType() {
        return TransactionType.CLPRCREATECHANNEL;
    }

    @Override
    protected void doUpdateTransaction(Transaction transaction, RecordItem recordItem) {
        if (!recordItem.isSuccessful()) {
            return;
        }

        final var transactionBody = recordItem.getTransactionBody().getClprCreateChannel();
        final var clprContext = recordItem.getClprContext();
        final var entry = clprContext == null ? null : clprContext.getClprChannel();
        if (ClprStateChangeUtil.isMissingStateChange(
                entry, "clpr_channel_value", "ClprCreateChannel", recordItem.getConsensusTimestamp())) {
            return;
        }

        final long consensusTimestamp = recordItem.getConsensusTimestamp();
        final var clprChannelValue = entry.value();

        final var builder = ClprStateChangeUtil.populateFromStateChange(entry);
        final var clprChannel = builder.chainId(clprChannelValue.getChainId())
                .configProofBytes(DomainUtils.toBytes(transactionBody.getConfigProofBytes()))
                .createdTimestamp(consensusTimestamp)
                .endpointManifestProofBytes(DomainUtils.toBytes(transactionBody.getEndpointManifestProofBytes()))
                .peerVerifier(DomainUtils.toBytes(transactionBody.getPeerVerifier()))
                .salt(DomainUtils.toBytes(transactionBody.getSalt()))
                .timestampRange(Range.atLeast(consensusTimestamp))
                .verifierContractId(ClprStateChangeUtil.orZero(transaction.getEntityId()))
                .verifierFingerprint(DomainUtils.toBytes(clprChannelValue.getVerifierFingerprint()))
                .build();
        entityListener.onClprChannel(clprChannel);
    }
}

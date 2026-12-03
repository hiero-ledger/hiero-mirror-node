// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import com.google.common.collect.Range;
import jakarta.inject.Named;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnectorStatus;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.domain.EntityIdService;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;

@Named
@RequiredArgsConstructor
final class ClprCreateConnectorTransactionHandler extends AbstractTransactionHandler {

    private final EntityIdService entityIdService;
    private final EntityListener entityListener;

    @Override
    public EntityId getEntity(RecordItem recordItem) {
        final var contractId =
                recordItem.getTransactionBody().getClprCreateConnector().getConnectorContract();
        // A failed transaction can name a non-existent contract, which is expected and not worth a recoverable error
        return entityIdService.lookup(contractId, recordItem.isSuccessful()).orElse(EntityId.EMPTY);
    }

    @Override
    public TransactionType getType() {
        return TransactionType.CLPRCREATECONNECTOR;
    }

    @Override
    protected void doUpdateTransaction(Transaction transaction, RecordItem recordItem) {
        if (!recordItem.isSuccessful()) {
            return;
        }

        // The body carries every field the row needs, so no state-change lookup is required.
        final var transactionBody = recordItem.getTransactionBody().getClprCreateConnector();
        final long consensusTimestamp = recordItem.getConsensusTimestamp();
        final var connectorContractId = transaction.getEntityId();
        final var connector = ClprConnector.builder()
                .adminKey(DomainUtils.toBytes(transactionBody.getAdminKey().toByteString()))
                .channelId(DomainUtils.toBytes(transactionBody.getChannelId()))
                .connectorContractId(ClprStateChanges.orZero(connectorContractId))
                .connectorId(DomainUtils.toBytes(transactionBody.getConnectorId()))
                .createdTimestamp(consensusTimestamp)
                .identityKey(
                        DomainUtils.toBytes(transactionBody.getIdentityKey().toByteString()))
                .lockedStake(transactionBody.getLockedStake())
                .salt(DomainUtils.toBytes(transactionBody.getSalt()))
                .status(ClprConnectorStatus.ACTIVE)
                .timestampRange(Range.atLeast(consensusTimestamp))
                .build();
        entityListener.onClprConnector(connector);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import com.hederahashgraph.api.proto.java.AccountID;
import jakarta.inject.Named;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.schedule.Schedule;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.domain.EntityIdService;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.parser.record.entity.EntityProperties;
import org.hiero.mirror.importer.util.Utility;

@Named
final class ScheduleCreateTransactionHandler extends AbstractEntityCrudTransactionHandler {

    private final EntityProperties entityProperties;

    ScheduleCreateTransactionHandler(
            EntityIdService entityIdService, EntityListener entityListener, EntityProperties entityProperties) {
        super(entityIdService, entityListener, TransactionType.SCHEDULECREATE);
        this.entityProperties = entityProperties;
    }

    @Override
    public EntityId getEntity(RecordItem recordItem) {
        return EntityId.of(recordItem.getTransactionRecord().getReceipt().getScheduleID());
    }

    @Override
    protected void doUpdateEntity(Entity entity, RecordItem recordItem) {
        var transactionBody = recordItem.getTransactionBody().getScheduleCreate();

        if (transactionBody.hasAdminKey()) {
            entity.setKey(transactionBody.getAdminKey().toByteArray());
        }

        entity.setMemo(transactionBody.getMemo());
        entity.setType(EntityType.SCHEDULE);
        entityListener.onEntity(entity);
    }

    @Override
    protected void doUpdateTransaction(final Transaction transaction, final RecordItem recordItem) {
        if (!recordItem.isSuccessful() || !entityProperties.getPersist().isSchedules()) {
            return;
        }

        final long consensusTimestamp = recordItem.getConsensusTimestamp();
        final var scheduleId = transaction.getEntityId();
        if (EntityId.isEmpty(scheduleId)) {
            Utility.handleRecoverableError(
                    "Missing schedule id in ScheduleCreateTransaction receipt at {}", consensusTimestamp);
            return;
        }

        final var body = recordItem.getTransactionBody().getScheduleCreate();
        final var parentRecordItem = recordItem.getParent();
        var creatorAccount = recordItem.getPayerAccountId();

        if (parentRecordItem != null && parentRecordItem.getEthereumTransaction() != null) {
            final var functionResult = parentRecordItem.getContractResult();

            if (functionResult != null && !AccountID.getDefaultInstance().equals(functionResult.getSenderId())) {
                final var senderId = EntityId.tryOf(functionResult.getSenderId());
                if (!EntityId.isEmpty(senderId)) {
                    creatorAccount = senderId;
                }
            }
        }

        var expirationTime =
                body.hasExpirationTime() ? DomainUtils.timestampInNanosMax(body.getExpirationTime()) : null;
        var payerAccount = body.hasPayerAccountID() ? EntityId.tryOf(body.getPayerAccountID()) : EntityId.EMPTY;
        payerAccount = EntityId.isEmpty(payerAccount) ? creatorAccount : payerAccount;

        final var schedule = new Schedule();
        schedule.setConsensusTimestamp(consensusTimestamp);
        schedule.setCreatorAccountId(creatorAccount);
        schedule.setExpirationTime(expirationTime);
        schedule.setPayerAccountId(payerAccount);
        schedule.setScheduleId(scheduleId);
        schedule.setTransactionBody(body.getScheduledTransactionBody().toByteArray());
        schedule.setWaitForExpiry(body.getWaitForExpiry());
        entityListener.onSchedule(schedule);

        recordItem.addEntityId(payerAccount);
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.CLOSING_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprDeleteChannelTransactionBody;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionBody;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.transaction.ClprContext;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.util.DomainUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.util.Version;

final class ClprDeleteChannelTransactionHandlerTest extends AbstractTransactionHandlerTest {

    @Override
    protected TransactionHandler getTransactionHandler() {
        return new ClprDeleteChannelTransactionHandler(entityListener);
    }

    @Override
    protected TransactionBody.Builder getDefaultTransactionBody() {
        return TransactionBody.newBuilder()
                .setClprDeleteChannel(ClprDeleteChannelTransactionBody.newBuilder()
                        .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32))));
    }

    @Override
    protected EntityType getExpectedEntityIdType() {
        return null;
    }

    @Test
    void updateTransactionChannelExists() {
        // given
        final var transactionBody = getDefaultTransactionBody().build();
        final var body = transactionBody.getClprDeleteChannel();
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(body.getChannelId())
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.CLOSING)
                .setNextMessageId(5)
                .setAckedMessageId(4)
                .setSentRunningHash(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setReceivedMessageId(3)
                .setReceivedRunningHash(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .build();
        final var recordItem =
                buildRecordItem(transactionBody, getDefaultTransactionRecord().build(), clprChannelValue);
        final var transaction = domainBuilder.transaction().get();
        final var captor = ArgumentCaptor.forClass(ClprChannel.class);

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue())
                .returns(DomainUtils.toBytes(body.getChannelId()), ClprChannel::getChannelId)
                .returns(CLOSING_VALUE, ClprChannel::getStatus)
                .returns(5L, ClprChannel::getNextMessageId)
                .returns(4L, ClprChannel::getAckedMessageId)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange);
        verifyNoMoreInteractions(entityListener);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void updateTransactionMissingStateChange(CapturedOutput output) {
        // given -- a successful deletion unexpectedly has no channel state change
        final var recordItem = buildRecordItem(
                getDefaultTransactionBody().build(),
                getDefaultTransactionRecord().build(),
                null);
        final var transaction = domainBuilder.transaction().get();

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verifyNoMoreInteractions(entityListener);
        assertThat(output.getAll())
                .contains("No clpr_channel_value state change found for successful ClprDeleteChannel");
    }

    @Test
    void updateTransactionUnsuccessful() {
        // given -- a failed deletion carries no state change, but one present must still be ignored
        final var transactionBody = getDefaultTransactionBody().build();
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(transactionBody.getClprDeleteChannel().getChannelId())
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.CLOSING)
                .build();
        final var recordItem = buildRecordItem(
                transactionBody,
                getDefaultTransactionRecord()
                        .setReceipt(getTransactionReceipt(ResponseCodeEnum.INVALID_SIGNATURE))
                        .build(),
                clprChannelValue);
        final var transaction = domainBuilder.transaction().get();

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verifyNoInteractions(entityListener);
    }

    private RecordItem buildRecordItem(
            TransactionBody body,
            TransactionRecord transactionRecord,
            com.hederahashgraph.api.proto.java.ClprChannel clprChannel) {
        final var transaction = Transaction.newBuilder()
                .setSignedTransactionBytes(SignedTransaction.newBuilder()
                        .setBodyBytes(body.toByteString())
                        .setSigMap(getDefaultSigMap())
                        .build()
                        .toByteString())
                .build();
        return RecordItem.builder()
                .entityTransactionPredicate(entityProperties.getPersist()::shouldPersistEntityTransaction)
                .hapiVersion(new Version(0, 28, 0))
                .transaction(transaction)
                .transactionRecord(transactionRecord)
                .clprContext(ClprContext.builder()
                        .clprChannels(
                                clprChannel == null
                                        ? List.of()
                                        : List.of(new ClprChannelEntry(
                                                clprChannel.getChannelId(), clprChannelMapUpdate(clprChannel))))
                        .build())
                .build();
    }
}

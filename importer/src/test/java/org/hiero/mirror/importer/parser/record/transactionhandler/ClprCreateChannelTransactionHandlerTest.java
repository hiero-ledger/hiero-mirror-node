// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.Range;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprCreateChannelTransactionBody;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.SignedTransaction;
import com.hederahashgraph.api.proto.java.Transaction;
import com.hederahashgraph.api.proto.java.TransactionBody;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.entity.EntityId;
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

final class ClprCreateChannelTransactionHandlerTest extends AbstractTransactionHandlerTest {

    @Override
    protected TransactionHandler getTransactionHandler() {
        when(entityIdService.lookup(eq(contractId), anyBoolean())).thenReturn(Optional.of(defaultEntityId));
        return new ClprCreateChannelTransactionHandler(entityIdService, entityListener);
    }

    @Override
    protected TransactionBody.Builder getDefaultTransactionBody() {
        return TransactionBody.newBuilder()
                .setClprCreateChannel(ClprCreateChannelTransactionBody.newBuilder()
                        .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                        .setConfigProofBytes(DomainUtils.fromBytes(domainBuilder.bytes(16)))
                        .setEndpointManifestProofBytes(DomainUtils.fromBytes(domainBuilder.bytes(16)))
                        .setPeerVerifier(DomainUtils.fromBytes(domainBuilder.bytes(20)))
                        .setSalt(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                        .setVerifierContract(contractId));
    }

    @Override
    protected EntityType getExpectedEntityIdType() {
        return EntityType.CONTRACT;
    }

    @Test
    void updateTransaction() {
        // given
        final var transactionBody = getDefaultTransactionBody().build();
        final var body = transactionBody.getClprCreateChannel();
        final var channelValue = channelValue(body, contractId);
        final var recordItem = buildRecordItem(transactionBody, getDefaultTransactionRecord(), channelValue);
        final var transaction = domainBuilder
                .transaction()
                .customize(t -> t.entityId(transactionHandler.getEntity(recordItem)))
                .get();
        final var captor = ArgumentCaptor.forClass(ClprChannel.class);

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        final long consensusTimestamp = recordItem.getConsensusTimestamp();
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue())
                .returns(DomainUtils.toBytes(body.getChannelId()), ClprChannel::getChannelId)
                .returns(channelValue.getChainId(), ClprChannel::getChainId)
                .returns(DomainUtils.toBytes(body.getConfigProofBytes()), ClprChannel::getConfigProofBytes)
                .returns(consensusTimestamp, ClprChannel::getCreatedTimestamp)
                .returns(
                        DomainUtils.toBytes(body.getEndpointManifestProofBytes()),
                        ClprChannel::getEndpointManifestProofBytes)
                .returns(DomainUtils.toBytes(body.getPeerVerifier()), ClprChannel::getPeerVerifier)
                .returns(DomainUtils.toBytes(body.getSalt()), ClprChannel::getSalt)
                .returns(ACTIVE_VALUE, ClprChannel::getStatus)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange)
                .returns(defaultEntityId, ClprChannel::getVerifierContractId)
                .returns(
                        DomainUtils.toBytes(channelValue.getVerifierFingerprint()),
                        ClprChannel::getVerifierFingerprint);
    }

    @Test
    void updateTransactionUnresolvedVerifier() {
        // given
        final var evmContractId = ContractID.newBuilder()
                .setEvmAddress(DomainUtils.fromBytes(domainBuilder.evmAddress()))
                .build();
        final var transactionBody = getDefaultTransactionBody().build();
        final var body = transactionBody.getClprCreateChannel().toBuilder()
                .setVerifierContract(evmContractId)
                .build();
        final var recordItem = buildRecordItem(
                transactionBody.toBuilder().setClprCreateChannel(body).build(),
                getDefaultTransactionRecord(),
                channelValue(body, evmContractId));
        when(entityIdService.lookup(evmContractId, true)).thenReturn(Optional.empty());
        final var transaction = domainBuilder
                .transaction()
                .customize(t -> t.entityId(transactionHandler.getEntity(recordItem)))
                .get();
        final var captor = ArgumentCaptor.forClass(ClprChannel.class);

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then -- ZERO, not EMPTY: EntityIdConverter persists ZERO as 0 and EMPTY as NULL, and the column is not null
        assertThat(transaction.getEntityId()).isEqualTo(EntityId.EMPTY);
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue().getVerifierContractId()).isSameAs(EntityId.ZERO);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void updateTransactionMissingStateChange(CapturedOutput output) {
        // given -- a successful creation unexpectedly has no channel state change
        final var recordItem =
                buildRecordItem(getDefaultTransactionBody().build(), getDefaultTransactionRecord(), null);
        final var transaction = domainBuilder.transaction().get();

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verifyNoInteractions(entityListener);
        assertThat(output.getAll())
                .contains("No clpr_channel_value state change found for successful ClprCreateChannel");
    }

    @Test
    void updateTransactionUnsuccessful() {
        // given
        final var transactionBody = getDefaultTransactionBody().build();
        final var channelValue = channelValue(transactionBody.getClprCreateChannel(), contractId);
        final var recordItem = buildRecordItem(
                transactionBody,
                getDefaultTransactionRecord().setReceipt(getTransactionReceipt(ResponseCodeEnum.INVALID_SIGNATURE)),
                channelValue);
        final var transaction = domainBuilder.transaction().get();

        // when
        transactionHandler.updateTransaction(transaction, recordItem);

        // then
        verifyNoInteractions(entityListener);
    }

    private com.hederahashgraph.api.proto.java.ClprChannel channelValue(
            ClprCreateChannelTransactionBody body, ContractID verifierContract) {
        return com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChainId("hedera:mainnet")
                .setChannelId(body.getChannelId())
                .setNextMessageId(1)
                .setSalt(body.getSalt())
                .setStatus(ClprChannelStatus.ACTIVE)
                .setVerifierContract(verifierContract)
                .setVerifierFingerprint(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .build();
    }

    private RecordItem buildRecordItem(
            TransactionBody body,
            TransactionRecord.Builder transactionRecord,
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
                .transactionRecord(transactionRecord.build())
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

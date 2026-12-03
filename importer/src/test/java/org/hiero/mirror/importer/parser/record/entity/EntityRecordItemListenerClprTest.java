// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.entity;

import static com.hedera.hapi.services.auxiliary.clpr.legacy.ClprMaintenanceReason.ENDPOINT_MANIFEST_RECONCILIATION_VALUE;
import static com.hedera.hapi.services.auxiliary.clpr.legacy.ClprMaintenanceReason.GENESIS_INITIALIZATION_VALUE;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_REPLY_FIELD_NUMBER;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprConnectorMapUpdate;

import com.google.common.collect.Range;
import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.hedera.hapi.block.stream.output.protoc.MapChangeKey;
import com.hedera.hapi.block.stream.output.protoc.MapChangeValue;
import com.hedera.hapi.block.stream.output.protoc.MapUpdateChange;
import com.hedera.hapi.block.stream.output.protoc.SingletonUpdateChange;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprConnectorKey;
import com.hederahashgraph.api.proto.java.ClprMessageKey;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import com.hederahashgraph.api.proto.java.ClprMessageReply;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import com.hederahashgraph.api.proto.java.ClprMessageValue;
import com.hederahashgraph.api.proto.java.ClprThrottles;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.Timestamp;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.AbstractClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnectorStatus;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration;
import org.hiero.mirror.common.domain.clpr.ClprMaintenance;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprServiceEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.StateChangeContext;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.repository.ClprChannelRepository;
import org.hiero.mirror.importer.repository.ClprConnectorRepository;
import org.hiero.mirror.importer.repository.ClprEndpointManifestRepository;
import org.hiero.mirror.importer.repository.ClprLedgerConfigurationRepository;
import org.hiero.mirror.importer.repository.ClprMaintenanceRepository;
import org.hiero.mirror.importer.repository.ClprMessageRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@RequiredArgsConstructor
final class EntityRecordItemListenerClprTest extends AbstractEntityRecordItemListenerTest {

    private final ClprChannelRepository clprChannelRepository;
    private final ClprConnectorRepository clprConnectorRepository;
    private final ClprEndpointManifestRepository clprEndpointManifestRepository;
    private final ClprLedgerConfigurationRepository clprLedgerConfigurationRepository;
    private final ClprMaintenanceRepository clprMaintenanceRepository;
    private final ClprMessageRepository clprMessageRepository;

    @BeforeEach
    @AfterEach
    void resetPersistProperties() {
        entityProperties.getPersist().setClpr(true);
    }

    @ParameterizedTest
    @EnumSource(ContractIdType.class)
    void clprCreateChannel(ContractIdType contractIdType) {
        final var verifier = domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.CONTRACT).alias(null))
                .persist();
        final var verifierContract = contractId(contractIdType, verifier);
        final var channelId = recordItemBuilder.bytes(32);
        final var channelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChainId("hedera:mainnet")
                .setChannelId(channelId)
                .setStatus(ClprChannelStatus.ACTIVE)
                .setVerifierContract(verifierContract)
                .setVerifierFingerprint(recordItemBuilder.bytes(32))
                .build();
        final var recordItem = recordItemBuilder
                .clprCreateChannel()
                .transactionBody(b -> b.setChannelId(channelId).setVerifierContract(verifierContract))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue)))))
                .build();
        final var body = recordItem.getTransactionBody().getClprCreateChannel();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(recordItem.getConsensusTimestamp(), ClprChannel::getCreatedTimestamp)
                .returns(channelValue.getChainId(), ClprChannel::getChainId)
                .returns(verifier.toEntityId(), ClprChannel::getVerifierContractId)
                .returns(
                        DomainUtils.toBytes(channelValue.getVerifierFingerprint()), ClprChannel::getVerifierFingerprint)
                .returns(DomainUtils.toBytes(body.getPeerVerifier()), ClprChannel::getPeerVerifier)
                .returns(DomainUtils.toBytes(body.getSalt()), ClprChannel::getSalt)
                .returns(DomainUtils.toBytes(body.getConfigProofBytes()), ClprChannel::getConfigProofBytes)
                .returns(
                        DomainUtils.toBytes(body.getEndpointManifestProofBytes()),
                        ClprChannel::getEndpointManifestProofBytes)
                .returns(channelValue.getStatusValue(), ClprChannel::getStatus)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange);
    }

    @Test
    void clprCreateChannelFullValue() {
        // given -- every field populates on create
        final var recordItem = recordItemBuilder.clprCreateChannel().build();
        final var value = recordItem.getClprContext().getClprChannel().value();
        final var endpoint = value.getEndpointManifest().getEndpoints(0);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(value.getChannelId())))
                .get()
                .returns(value.getChainId(), ClprChannel::getChainId)
                .returns(DomainUtils.toBytes(value.getChannelContext()), ClprChannel::getChannelContext)
                .returns(value.getEndpointManifestVersion(), ClprChannel::getEndpointManifestVersion)
                .returns(
                        DomainUtils.timestampInNanosMax(value.getLastConfigTimestamp()),
                        ClprChannel::getLastConfigTimestamp)
                .returns(
                        DomainUtils.timestampInNanosMax(value.getPeerConfigTimestamp()),
                        ClprChannel::getPeerConfigTimestamp)
                .returns(DomainUtils.toBytes(value.getTrustAnchor()), ClprChannel::getTrustAnchor)
                .returns(DomainUtils.toBytes(value.getTrustAnchorId()), ClprChannel::getTrustAnchorId)
                .returns(
                        List.of(ClprEndpoint.builder()
                                .accountId(DomainUtils.toBytes(endpoint.getAccountId()))
                                .serviceEndpoint(new ClprServiceEndpoint("127.0.0.1", 32100))
                                .tlsCertificate(new byte[0])
                                .build()),
                        ClprChannel::getEndpointManifest)
                .satisfies(c -> softly.assertThat(c.getPeerThrottle())
                        .returns(100L, ClprThrottle::getMaxMessagesPerBundle)
                        .returns(65_536L, ClprThrottle::getMaxMessagePayloadBytes)
                        .returns(1_000_000L, ClprThrottle::getMaxGasPerMessage)
                        .returns(1000L, ClprThrottle::getMaxQueueDepth)
                        .returns(1_048_576L, ClprThrottle::getMaxSyncBytes));
    }

    @Test
    void clprCreateChannelSparseValue() {
        // given -- no trust anchor, manifest, throttles or timestamps, and empty proof bytes on the body
        final var channelId = recordItemBuilder.bytes(32);
        final var channelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(channelId)
                .setStatus(ClprChannelStatus.ACTIVE)
                .build();
        final var recordItem = recordItemBuilder
                .clprCreateChannel()
                .transactionBody(
                        b -> b.setChannelId(channelId).clearConfigProofBytes().clearEndpointManifestProofBytes())
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue)))))
                .build();

        // when
        parseRecordItemAndCommit(recordItem);

        // then -- the not-null columns persist as empty values
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .satisfies(c -> softly.assertThat(c.getConfigProofBytes()).isEmpty())
                .satisfies(c ->
                        softly.assertThat(c.getEndpointManifestProofBytes()).isEmpty())
                .satisfies(c -> softly.assertThat(c.getTrustAnchor()).isEmpty())
                .satisfies(c -> softly.assertThat(c.getTrustAnchorId()).isEmpty())
                .returns(List.of(), ClprChannel::getEndpointManifest)
                .returns(null, ClprChannel::getLastConfigTimestamp)
                .returns(null, ClprChannel::getPeerConfigTimestamp);
    }

    @Test
    void clprCreateChannelUnresolvedVerifier() {
        final var verifierContract = ContractID.newBuilder()
                .setEvmAddress(recordItemBuilder.bytes(20))
                .build();
        final var channelId = recordItemBuilder.bytes(32);
        final var channelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(channelId)
                .setStatus(ClprChannelStatus.ACTIVE)
                .setVerifierContract(verifierContract)
                .build();
        final var recordItem = recordItemBuilder
                .clprCreateChannel()
                .transactionBody(b -> b.setChannelId(channelId).setVerifierContract(verifierContract))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue)))))
                .build();

        parseRecordItemAndCommit(recordItem);

        // then -- persisted with the not-null verifier_contract_id sentineled to EntityId.ZERO/EMPTY (0.0.0)
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(EntityId.EMPTY, ClprChannel::getVerifierContractId);
    }

    @Test
    void clprCreateChannelMissingStateChange() {
        final var recordItem = recordItemBuilder
                .clprCreateChannel()
                .recordItem(r -> r.clprContextBuilder().clprChannels(List.of()))
                .build();

        parseRecordItemAndCommit(recordItem);

        // then -- the transaction is still ingested and the importer does not halt
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.count()).isZero();
    }

    @Test
    void clprCreateChannelInvalidTransaction() {
        final var recordItem = recordItemBuilder
                .clprCreateChannel()
                .status(ResponseCodeEnum.INSUFFICIENT_ACCOUNT_BALANCE)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.count()).isZero();
    }

    @Test
    void clprDeleteChannel() {
        // given -- a live channel row must already exist since ClprDeleteChannel only ever patches counters/status
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();
        final var channelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setAckedMessageId(4)
                .setChannelId(channelId)
                .setNextMessageId(5)
                .setReceivedMessageId(3)
                .setReceivedRunningHash(recordItemBuilder.bytes(32))
                .setSentRunningHash(recordItemBuilder.bytes(32))
                .setStatus(ClprChannelStatus.CLOSING)
                .build();
        final var recordItem = recordItemBuilder
                .clprDeleteChannel()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue)))))
                .build();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(4L, ClprChannel::getAckedMessageId)
                .returns(5L, ClprChannel::getNextMessageId)
                .returns(3L, ClprChannel::getReceivedMessageId)
                .returns(ClprChannelStatus.CLOSING_VALUE, ClprChannel::getStatus)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange);
    }

    @Test
    void clprDeleteChannelInvalidTransaction() {
        final var createChannel = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createChannel);
        final var channelId =
                createChannel.getTransactionBody().getClprCreateChannel().getChannelId();
        final var id = DomainUtils.toBytes(channelId);
        final var before = clprChannelRepository.findById(id).orElseThrow();
        softly.assertThat(findHistory(ClprChannel.class)).isEmpty();
        final var channelValue = createChannel.getClprContext().getClprChannel().value().toBuilder()
                .setStatus(ClprChannelStatus.CLOSING)
                .build();
        final var recordItem = recordItemBuilder
                .clprDeleteChannel()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue)))))
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.count()).isEqualTo(1);
        softly.assertThat(clprChannelRepository.findById(id).orElseThrow())
                .usingRecursiveComparison()
                .isEqualTo(before);
        softly.assertThat(findHistory(ClprChannel.class)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(ContractIdType.class)
    void clprCreateConnector(ContractIdType contractIdType) {
        final var contract = domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.CONTRACT).alias(null))
                .persist();
        final var connectorContract = contractId(contractIdType, contract);
        final var channelId = recordItemBuilder.bytes(32);
        final var connectorId = recordItemBuilder.bytes(32);
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var connectorValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .setConnectorContract(connectorContract)
                .setAdminKey(recordItemBuilder.key())
                .setLockedStake(100_000_000L)
                .build();
        final var recordItem = recordItemBuilder
                .clprCreateConnector()
                .transactionBody(b -> b.setChannelId(channelId)
                        .setConnectorId(connectorId)
                        .setConnectorContract(connectorContract)
                        .setAdminKey(connectorValue.getAdminKey())
                        .setLockedStake(connectorValue.getLockedStake()))
                .recordItem(r -> r.clprContextBuilder()
                        .clprConnectors(List.of(new StateChangeContext.ClprConnectorEntry(
                                connectorKey, clprConnectorMapUpdate(connectorKey, connectorValue)))))
                .build();
        final var body = recordItem.getTransactionBody().getClprCreateConnector();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprConnectorRepository.findAll())
                .hasSize(1)
                .first()
                .returns(DomainUtils.toBytes(body.getAdminKey().toByteString()), ClprConnector::getAdminKey)
                .returns(DomainUtils.toBytes(body.getChannelId()), ClprConnector::getChannelId)
                .returns(contract.toEntityId(), ClprConnector::getConnectorContractId)
                .returns(DomainUtils.toBytes(body.getConnectorId()), ClprConnector::getConnectorId)
                .returns(recordItem.getConsensusTimestamp(), ClprConnector::getCreatedTimestamp)
                .returns(DomainUtils.toBytes(body.getIdentityKey().toByteString()), ClprConnector::getIdentityKey)
                .returns(body.getLockedStake(), ClprConnector::getLockedStake)
                .returns(DomainUtils.toBytes(body.getSalt()), ClprConnector::getSalt)
                .returns(ClprConnectorStatus.ACTIVE, ClprConnector::getStatus)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprConnector::getTimestampRange);
        softly.assertThat(getDbTransaction(recordItem.getTransactionRecord().getConsensusTimestamp())
                        .getEntityId())
                .isEqualTo(contract.toEntityId());

        // A subsequent full state change still carries the original ContractID representation.
        final var updatedConnector =
                connectorValue.toBuilder().setInFlightMessageCount(1).build();
        final var update = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(body.getChannelId()))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of())
                        .clprConnectors(List.of(new StateChangeContext.ClprConnectorEntry(
                                connectorKey, clprConnectorMapUpdate(connectorKey, updatedConnector))))
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();
        parseRecordItemAndCommit(update);

        softly.assertThat(clprConnectorRepository.findAll())
                .hasSize(1)
                .first()
                .returns(contract.toEntityId(), ClprConnector::getConnectorContractId)
                .returns(DomainUtils.toBytes(body.getIdentityKey().toByteString()), ClprConnector::getIdentityKey)
                .returns(DomainUtils.toBytes(body.getSalt()), ClprConnector::getSalt)
                .returns(1L, ClprConnector::getInFlightMessageCount);
    }

    @Test
    void clprCreateConnectorInvalidTransaction() {
        final var recordItem = recordItemBuilder
                .clprCreateConnector()
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprConnectorRepository.count()).isZero();
    }

    @Test
    void clprDeleteConnector() {
        // given -- an existing connector identified by its channel ID and connector ID
        final var seedConnector = domainBuilder.clprConnector().persist();
        final var recordItem = recordItemBuilder
                .clprDeleteConnector()
                .transactionBody(b -> b.setChannelId(DomainUtils.fromBytes(seedConnector.getChannelId()))
                        .setConnectorId(DomainUtils.fromBytes(seedConnector.getConnectorId())))
                .build();
        final var body = recordItem.getTransactionBody().getClprDeleteConnector();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(seedConnector.getChannelId(), seedConnector.getConnectorId())))
                .get()
                .returns(ClprConnectorStatus.DELETED, ClprConnector::getStatus)
                .returns(EntityId.of(body.getStakeRecipient()), ClprConnector::getStakeRecipientId)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprConnector::getTimestampRange);
    }

    @Test
    void clprDeleteConnectorInvalidTransaction() {
        final var seedConnector = domainBuilder.clprConnector().persist();
        final var recordItem = recordItemBuilder
                .clprDeleteConnector()
                .transactionBody(b -> b.setChannelId(DomainUtils.fromBytes(seedConnector.getChannelId()))
                        .setConnectorId(DomainUtils.fromBytes(seedConnector.getConnectorId())))
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(seedConnector.getChannelId(), seedConnector.getConnectorId())))
                .get()
                .returns(ClprConnectorStatus.ACTIVE, ClprConnector::getStatus);
    }

    @Test
    void clprSubmitBundle() {
        // given -- the live channel row and both referenced connector rows must already exist
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();

        final var patchedConnectorId = domainBuilder.bytes(32);
        domainBuilder
                .clprConnector()
                .customize(c -> c.channelId(DomainUtils.toBytes(channelId)).connectorId(patchedConnectorId))
                .persist();
        final var removedConnectorId = domainBuilder.bytes(32);
        domainBuilder
                .clprConnector()
                .customize(c -> c.channelId(DomainUtils.toBytes(channelId)).connectorId(removedConnectorId))
                .persist();

        final var channelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setAckedMessageId(0)
                .setChannelId(channelId)
                .setNextMessageId(2)
                .setReceivedMessageId(0)
                .setReceivedRunningHash(recordItemBuilder.bytes(32))
                .setSentRunningHash(recordItemBuilder.bytes(32))
                .setStatus(ClprChannelStatus.ACTIVE)
                .build();
        final var messageKey = ClprMessageKey.newBuilder()
                .setChannelId(channelId)
                .setMessageId(1)
                .build();
        final var messageValue = ClprMessageValue.newBuilder()
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessage(com.hederahashgraph.api.proto.java.ClprMessage.newBuilder()
                                .setConnectorId(DomainUtils.fromBytes(patchedConnectorId))
                                .setMessageData(recordItemBuilder.bytes(16))
                                .setSender(recordItemBuilder.bytes(20))
                                .setTargetApplication(recordItemBuilder.bytes(20))))
                .setRunningHashAfterProcessing(recordItemBuilder.bytes(32))
                .build();
        final var patchedConnectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(DomainUtils.fromBytes(patchedConnectorId))
                .build();
        final var patchedConnectorValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setLockedStake(90_000_000L)
                .setSlashCount(1)
                .setInFlightMessageCount(1)
                .build();
        final var removedConnectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(DomainUtils.fromBytes(removedConnectorId))
                .build();

        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, channelValue))))
                        .clprConnectors(List.of(new StateChangeContext.ClprConnectorEntry(
                                patchedConnectorKey,
                                clprConnectorMapUpdate(patchedConnectorKey, patchedConnectorValue))))
                        .clprConnectorsRemoved(List.of(removedConnectorKey))
                        .clprMessages(List.of(new StateChangeContext.ClprMessageEntry(messageKey, messageValue))))
                .build();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(2L, ClprChannel::getNextMessageId)
                .returns(ClprChannelStatus.ACTIVE_VALUE, ClprChannel::getStatus);
        softly.assertThat(clprMessageRepository.findAll())
                .hasSize(1)
                .first()
                .returns(DomainUtils.toBytes(channelId), ClprMessage::getChannelId)
                .returns(1L, ClprMessage::getMessageId)
                .returns(patchedConnectorId, ClprMessage::getConnectorId);
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(DomainUtils.toBytes(channelId), patchedConnectorId)))
                .get()
                .returns(90_000_000L, ClprConnector::getLockedStake)
                .returns(1L, ClprConnector::getSlashCount)
                .returns(1L, ClprConnector::getInFlightMessageCount)
                .returns(ClprConnectorStatus.ACTIVE, ClprConnector::getStatus);
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(DomainUtils.toBytes(channelId), removedConnectorId)))
                .get()
                .returns(ClprConnectorStatus.DELETED, ClprConnector::getStatus);
    }

    @Test
    void clprSubmitBundleAck() {
        // given -- the live channel and connector rows exist, with a message in flight. The ack is built after the
        // create so its consensus timestamp is later and closes the channel's current version.
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelEntry = createRecordItem.getClprContext().getClprChannel();
        final var channelId = DomainUtils.toBytes(channelEntry.channelId());
        final var connectorIdBytes = recordItemBuilder.bytes(32);
        final var connectorId = DomainUtils.toBytes(connectorIdBytes);
        domainBuilder
                .clprConnector()
                .customize(c -> c.channelId(channelId).connectorId(connectorId).inFlightMessageCount(1L))
                .persist();
        final var ack = recordItemBuilder
                .clprSubmitBundleAck(channelEntry.channelId(), connectorIdBytes)
                .build();

        // when
        parseRecordItemAndCommit(ack);

        // then -- the ack advances the channel ids and clears the in-flight count; no message row is written
        final var value = ack.getClprContext().getClprChannel().value();
        softly.assertThat(clprChannelRepository.findById(channelId))
                .get()
                .returns(1L, ClprChannel::getAckedMessageId)
                .returns(1L, ClprChannel::getReceivedMessageId)
                .returns(2L, ClprChannel::getNextMessageId)
                .returns(DomainUtils.toBytes(value.getReceivedRunningHash()), ClprChannel::getReceivedRunningHash)
                .returns(DomainUtils.toBytes(value.getSentRunningHash()), ClprChannel::getSentRunningHash);
        softly.assertThat(clprConnectorRepository.findById(new AbstractClprConnector.Id(channelId, connectorId)))
                .get()
                .returns(0L, ClprConnector::getInFlightMessageCount)
                .returns(100L, ClprConnector::getLockedStake)
                .returns(ClprConnectorStatus.ACTIVE, ClprConnector::getStatus);
        softly.assertThat(clprMessageRepository.count()).isZero();
    }

    @Test
    void clprChannelEndpointManifestShrinks() {
        // given -- the full channel update an endpoint eviction commits: the manifest loses an endpoint and every
        // other field is unchanged
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();
        final var created = createRecordItem.getClprContext().getClprChannel().value();
        final var evicted = created.toBuilder()
                .setEndpointManifest(created.getEndpointManifest().toBuilder().clearEndpoints())
                .build();
        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, evicted))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(List.of(), ClprChannel::getEndpointManifest)
                .returns(DomainUtils.toBytes(created.getTrustAnchor()), ClprChannel::getTrustAnchor)
                .returns(created.getEndpointManifestVersion(), ClprChannel::getEndpointManifestVersion)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange);
        softly.assertThat(findHistory(ClprChannel.class))
                .singleElement()
                .satisfies(c -> softly.assertThat(c.getEndpointManifest()).hasSize(1));
    }

    @Test
    void clprSubmitBundleResumesPausedChannelWithDataAndReply() {
        // given -- a channel paused by an earlier bundle
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();
        final var created = createRecordItem.getClprContext().getClprChannel().value();
        final var pauseRecordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId,
                                clprChannelMapUpdate(
                                        channelId,
                                        created.toBuilder()
                                                .setStatus(ClprChannelStatus.PAUSED)
                                                .build()))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();
        parseRecordItemAndCommit(pauseRecordItem);

        final var connectorId = recordItemBuilder.bytes(32);
        final var dataRunningHash = recordItemBuilder.bytes(32);
        final var replyRunningHash = recordItemBuilder.bytes(32);
        final var dataMessage = ClprMessageValue.newBuilder()
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessage(com.hederahashgraph.api.proto.java.ClprMessage.newBuilder()
                                .setConnectorId(connectorId)
                                .setMessageData(recordItemBuilder.bytes(16))
                                .setSender(recordItemBuilder.bytes(20))
                                .setTargetApplication(recordItemBuilder.bytes(20))))
                .setRunningHashAfterProcessing(dataRunningHash)
                .build();
        final var replyMessage = ClprMessageValue.newBuilder()
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessageReply(ClprMessageReply.newBuilder()
                                .setMessageId(1)
                                .setStatus(ClprMessageReplyStatus.CONNECTOR_NOT_FOUND)))
                .setRunningHashAfterProcessing(replyRunningHash)
                .build();
        final var resumed = created.toBuilder()
                .setNextMessageId(3)
                .setReceivedMessageId(1)
                .setReceivedRunningHash(recordItemBuilder.bytes(32))
                .setSentRunningHash(replyRunningHash)
                .build();
        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, clprChannelMapUpdate(channelId, resumed))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of(
                                new StateChangeContext.ClprMessageEntry(
                                        ClprMessageKey.newBuilder()
                                                .setChannelId(channelId)
                                                .setMessageId(1)
                                                .build(),
                                        dataMessage),
                                new StateChangeContext.ClprMessageEntry(
                                        ClprMessageKey.newBuilder()
                                                .setChannelId(channelId)
                                                .setMessageId(2)
                                                .build(),
                                        replyMessage))))
                .build();

        // when -- one bundle resumes the channel and commits a data message and a reply
        parseRecordItemAndCommit(recordItem);

        // then
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(ClprChannelStatus.ACTIVE_VALUE, ClprChannel::getStatus)
                .returns(3L, ClprChannel::getNextMessageId)
                .returns(1L, ClprChannel::getReceivedMessageId)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange);
        softly.assertThat(findHistory(ClprChannel.class))
                .extracting(ClprChannel::getStatus)
                .containsExactlyInAnyOrder(ClprChannelStatus.ACTIVE_VALUE, ClprChannelStatus.PAUSED_VALUE);
        final var messages = clprMessageRepository.findAll();
        softly.assertThat(messages).hasSize(2);
        softly.assertThat(messages)
                .filteredOn(m -> m.getMessageId() == 1L)
                .singleElement()
                .returns(MESSAGE_FIELD_NUMBER, ClprMessage::getMessageType)
                .returns(DomainUtils.toBytes(connectorId), ClprMessage::getConnectorId)
                .returns(DomainUtils.toBytes(dataRunningHash), ClprMessage::getRunningHash);
        softly.assertThat(messages)
                .filteredOn(m -> m.getMessageId() == 2L)
                .singleElement()
                .returns(MESSAGE_REPLY_FIELD_NUMBER, ClprMessage::getMessageType)
                .returns(1L, ClprMessage::getReplyToMessageId)
                .returns(ClprMessageReplyStatus.CONNECTOR_NOT_FOUND_VALUE, ClprMessage::getReplyStatus)
                .returns(DomainUtils.toBytes(replyRunningHash), ClprMessage::getRunningHash);
    }

    @Test
    void clprSubmitBundlePeerConfigTimestampHistorizes() {
        // given -- the live channel row must already exist. peer_config_timestamp/peer_throttles track the peer's
        // ledger configuration (consensus enforces strictly increasing config updates per channel), not per-message
        // traffic, so a partial update touching either must still historize the prior channel version.
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();

        final var firstPeerConfigTimestamp =
                Timestamp.newBuilder().setSeconds(1_700_000_000L).setNanos(1).build();
        final var firstChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setPeerConfigTimestamp(firstPeerConfigTimestamp)
                .setPeerThrottles(
                        ClprThrottles.newBuilder().setMaxMessagesPerBundle(10).build())
                .build();
        final var firstRecordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, partialClprChannelMapUpdate(channelId, firstChannelValue))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();

        // when -- first update sets both peer fields
        parseRecordItemAndCommit(firstRecordItem);

        // then
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(DomainUtils.timestampInNanosMax(firstPeerConfigTimestamp), ClprChannel::getPeerConfigTimestamp)
                .satisfies(
                        channel -> softly.assertThat(channel.getPeerThrottle().getMaxMessagesPerBundle())
                                .isEqualTo(10L));
        softly.assertThat(findHistory(ClprChannel.class))
                .singleElement()
                .returns(
                        Range.closedOpen(
                                createRecordItem.getConsensusTimestamp(), firstRecordItem.getConsensusTimestamp()),
                        ClprChannel::getTimestampRange);

        // given -- second update touches only peer_config_timestamp; peer_throttles must carry forward unchanged
        final var secondPeerConfigTimestamp =
                Timestamp.newBuilder().setSeconds(1_700_000_100L).setNanos(2).build();
        final var secondChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setPeerConfigTimestamp(secondPeerConfigTimestamp)
                .build();
        final var secondRecordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, partialClprChannelMapUpdate(channelId, secondChannelValue))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();

        // when
        parseRecordItemAndCommit(secondRecordItem);

        // then -- peer_config_timestamp advances, peer_throttles is carried forward unchanged, and the first
        // version historizes
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(
                        DomainUtils.timestampInNanosMax(secondPeerConfigTimestamp), ClprChannel::getPeerConfigTimestamp)
                .satisfies(
                        channel -> softly.assertThat(channel.getPeerThrottle().getMaxMessagesPerBundle())
                                .isEqualTo(10L));
        softly.assertThat(findHistory(ClprChannel.class))
                .hasSize(2)
                .anySatisfy(channel -> softly.assertThat(channel)
                        .returns(
                                Range.closedOpen(
                                        firstRecordItem.getConsensusTimestamp(),
                                        secondRecordItem.getConsensusTimestamp()),
                                ClprChannel::getTimestampRange));
    }

    @Test
    void clprSubmitBundleConnectorHistorizesOnLockedStakeAndSlashCount() {
        // given -- in_flight_message_count changes on every message and must not historize, while locked_stake and
        // slash_count change rarely and must historize the prior connector version
        final var seed = domainBuilder.clprConnector().persist();
        final var channelId = DomainUtils.fromBytes(seed.getChannelId());
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(DomainUtils.fromBytes(seed.getConnectorId()))
                .build();

        // when -- only in_flight_message_count changes
        final var inFlight = connectorUpdate(
                channelId,
                connectorKey,
                com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                        .setInFlightMessageCount(5)
                        .build());
        parseRecordItemAndCommit(inFlight);

        // then
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(seed.getChannelId(), seed.getConnectorId())))
                .get()
                .returns(5L, ClprConnector::getInFlightMessageCount)
                .returns(seed.getLockedStake(), ClprConnector::getLockedStake);
        softly.assertThat(findHistory(ClprConnector.class)).isEmpty();

        // when -- locked_stake changes
        final var lockedStake = connectorUpdate(
                channelId,
                connectorKey,
                com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                        .setLockedStake(seed.getLockedStake() + 1)
                        .build());
        parseRecordItemAndCommit(lockedStake);

        // then
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(seed.getChannelId(), seed.getConnectorId())))
                .get()
                .returns(seed.getLockedStake() + 1, ClprConnector::getLockedStake)
                .returns(5L, ClprConnector::getInFlightMessageCount);
        softly.assertThat(findHistory(ClprConnector.class))
                .singleElement()
                .returns(seed.getLockedStake(), ClprConnector::getLockedStake)
                .satisfies(
                        history -> softly.assertThat(history.getTimestampRange().upperEndpoint())
                                .isEqualTo(lockedStake.getConsensusTimestamp()));

        // when -- slash_count changes
        final var slashCount = connectorUpdate(
                channelId,
                connectorKey,
                com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                        .setSlashCount(1)
                        .build());
        parseRecordItemAndCommit(slashCount);

        // then
        softly.assertThat(clprConnectorRepository.findById(
                        new AbstractClprConnector.Id(seed.getChannelId(), seed.getConnectorId())))
                .get()
                .returns(1L, ClprConnector::getSlashCount)
                .returns(seed.getLockedStake() + 1, ClprConnector::getLockedStake);
        softly.assertThat(findHistory(ClprConnector.class))
                .hasSize(2)
                .anySatisfy(history -> softly.assertThat(history)
                        .returns(0L, ClprConnector::getSlashCount)
                        .returns(
                                Range.closedOpen(
                                        lockedStake.getConsensusTimestamp(), slashCount.getConsensusTimestamp()),
                                ClprConnector::getTimestampRange));
    }

    @Test
    void clprSubmitBundleOrderingViolationPausesActiveChannel() {
        // Model the block-stream outcome of an out-of-order reply on an ACTIVE channel: consensus pauses
        // the channel without enqueueing a message. The importer does not validate the bundle payload.
        final var createRecordItem = recordItemBuilder.clprCreateChannel().build();
        parseRecordItemAndCommit(createRecordItem);
        final var channelId =
                createRecordItem.getTransactionBody().getClprCreateChannel().getChannelId();
        final var existingMessage = domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(DomainUtils.toBytes(channelId)).messageId(1L))
                .persist();

        final var pausedValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setStatus(ClprChannelStatus.PAUSED)
                .build();
        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of(new StateChangeContext.ClprChannelEntry(
                                channelId, partialClprChannelMapUpdate(channelId, pausedValue))))
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(DomainUtils.toBytes(channelId)))
                .get()
                .returns(ClprChannelStatus.PAUSED_VALUE, ClprChannel::getStatus)
                .returns(Range.atLeast(recordItem.getConsensusTimestamp()), ClprChannel::getTimestampRange)
                .returns(createRecordItem.getConsensusTimestamp(), ClprChannel::getCreatedTimestamp);
        softly.assertThat(findHistory(ClprChannel.class))
                .singleElement()
                .returns(ClprChannelStatus.ACTIVE_VALUE, ClprChannel::getStatus)
                .returns(
                        Range.closedOpen(createRecordItem.getConsensusTimestamp(), recordItem.getConsensusTimestamp()),
                        ClprChannel::getTimestampRange);
        softly.assertThat(clprMessageRepository.findAll())
                .singleElement()
                .returns(existingMessage.getChannelId(), ClprMessage::getChannelId)
                .returns(existingMessage.getMessageId(), ClprMessage::getMessageId)
                .returns(existingMessage.getMessageData(), ClprMessage::getMessageData);
        softly.assertThat(clprConnectorRepository.count()).isZero();
    }

    @Test
    void clprSubmitBundleOrderingViolationOnPausedChannelHasNoStateChanges() {
        // Model an out-of-order reply on an already PAUSED channel without manifest/trust-anchor changes.
        // Consensus returns successfully without writing CLPR state; the inbound bundle is not an outbound
        // queue entry, and the existing message must remain intact.
        final var pausedChannel = domainBuilder
                .clprChannel()
                .customize(c -> c.status(ClprChannelStatus.PAUSED_VALUE))
                .persist();
        final var existingMessage = domainBuilder
                .clprMessage()
                .customize(m -> m.channelId(pausedChannel.getChannelId()).messageId(1L))
                .persist();
        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(DomainUtils.fromBytes(pausedChannel.getChannelId())))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of())
                        .clprConnectors(List.of())
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.findById(pausedChannel.getChannelId()))
                .get()
                .returns(ClprChannelStatus.PAUSED_VALUE, ClprChannel::getStatus)
                .returns(pausedChannel.getTimestampRange(), ClprChannel::getTimestampRange);
        softly.assertThat(findHistory(ClprChannel.class)).isEmpty();
        softly.assertThat(clprMessageRepository.findAll())
                .singleElement()
                .returns(existingMessage.getChannelId(), ClprMessage::getChannelId)
                .returns(existingMessage.getMessageId(), ClprMessage::getMessageId)
                .returns(existingMessage.getMessageData(), ClprMessage::getMessageData);
        softly.assertThat(clprConnectorRepository.count()).isZero();
        softly.assertThat(clprEndpointManifestRepository.findLatest()).isNull();
        softly.assertThat(clprLedgerConfigurationRepository.findLatest()).isNull();
        softly.assertThat(clprMaintenanceRepository.count()).isZero();
    }

    @Test
    void clprSubmitBundleInvalidTransaction() {
        final var recordItem = recordItemBuilder
                .clprSubmitBundle()
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprChannelRepository.count()).isZero();
        softly.assertThat(clprMessageRepository.count()).isZero();
        softly.assertThat(clprConnectorRepository.count()).isZero();
    }

    @Test
    void clprMaintenance() {
        final var recordItem = recordItemBuilder.clprMaintenance().build();
        final var manifestValue =
                recordItem.getClprContext().getClprEndpointManifestUpdate().getClprEndpointManifestValue();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprMaintenanceRepository.findAll())
                .hasSize(1)
                .first()
                .returns(recordItem.getConsensusTimestamp(), ClprMaintenance::getConsensusTimestamp)
                .returns(ENDPOINT_MANIFEST_RECONCILIATION_VALUE, ClprMaintenance::getReason);
        softly.assertThat(clprEndpointManifestRepository.findLatest())
                .isNotNull()
                .returns(recordItem.getConsensusTimestamp(), ClprEndpointManifest::getConsensusTimestamp)
                .returns(
                        DomainUtils.toBytes(manifestValue.getServiceAddress()), ClprEndpointManifest::getServiceAddress)
                .returns(manifestValue.getVersion(), ClprEndpointManifest::getVersion);
    }

    @Test
    void clprMaintenanceLedgerConfiguration() {
        final var recordItem =
                recordItemBuilder.clprMaintenanceLedgerConfiguration().build();
        final var configValue =
                recordItem.getClprContext().getClprLedgerConfigurationUpdate().getClprLedgerConfigurationValue();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprMaintenanceRepository.findAll())
                .hasSize(1)
                .first()
                .returns(GENESIS_INITIALIZATION_VALUE, ClprMaintenance::getReason);
        softly.assertThat(clprLedgerConfigurationRepository.findLatest())
                .isNotNull()
                .returns(recordItem.getConsensusTimestamp(), ClprLedgerConfiguration::getConsensusTimestamp)
                .returns(configValue.getChainId(), ClprLedgerConfiguration::getChainId)
                .returns(1_000_000_000L, ClprLedgerConfiguration::getConfigurationTimestamp)
                .returns(
                        Integer.toUnsignedLong(configValue.getProtocolVersion()),
                        ClprLedgerConfiguration::getProtocolVersion);
    }

    @Test
    void clprMaintenanceInvalidTransaction() {
        final var recordItem = recordItemBuilder
                .clprMaintenance()
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprMaintenanceRepository.count()).isZero();
        softly.assertThat(clprEndpointManifestRepository.findLatest()).isNull();
    }

    @Test
    void clprUpdateLedgerConfiguration() {
        // given -- the committed state differs from the submitted body, and the mirror stores the state
        final var recordItem = recordItemBuilder.clprUpdateLedgerConfiguration().build();
        final var configValue =
                recordItem.getClprContext().getClprLedgerConfigurationUpdate().getClprLedgerConfigurationValue();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprLedgerConfigurationRepository.findLatest())
                .isNotNull()
                .returns(recordItem.getConsensusTimestamp(), ClprLedgerConfiguration::getConsensusTimestamp)
                .returns(configValue.getChainId(), ClprLedgerConfiguration::getChainId)
                .returns(
                        Integer.toUnsignedLong(configValue.getProtocolVersion()),
                        ClprLedgerConfiguration::getProtocolVersion)
                .returns(
                        DomainUtils.toBytes(configValue.getServiceAddress()),
                        ClprLedgerConfiguration::getServiceAddress)
                .returns(
                        DomainUtils.toBytes(configValue.getInitialTrustAnchor()),
                        ClprLedgerConfiguration::getInitialTrustAnchor)
                .returns(
                        DomainUtils.toBytes(configValue.getInitialTrustAnchorId()),
                        ClprLedgerConfiguration::getInitialTrustAnchorId);
    }

    @Test
    void clprUpdateLedgerConfigurationAfterGenesisReplacesEndpointLimits() {
        // given -- genesis sets max_peer_endpoints, a later throttle update omits it
        final var genesis = recordItemBuilder.clprMaintenanceGenesis().build();
        parseRecordItemAndCommit(genesis);
        final var update = recordItemBuilder.clprUpdateLedgerConfiguration().build();

        // when
        parseRecordItemAndCommit(update);

        // then -- the stored limit follows the state value, so the omitted field is 0, not the genesis 100
        softly.assertThat(clprLedgerConfigurationRepository.findById(genesis.getConsensusTimestamp()))
                .get()
                .extracting(ClprLedgerConfiguration::getThrottle)
                .returns(100L, ClprThrottle::getMaxPeerEndpoints);
        softly.assertThat(clprLedgerConfigurationRepository.findById(update.getConsensusTimestamp()))
                .get()
                .extracting(ClprLedgerConfiguration::getThrottle)
                .returns(0L, ClprThrottle::getMaxPeerEndpoints)
                .returns(0L, ClprThrottle::getMaxLocalEndpoints)
                .returns(100L, ClprThrottle::getMaxMessagesPerBundle);
    }

    @Test
    void clprMaintenanceGenesis() {
        // given -- genesis writes an empty version 1 manifest and a configuration without trust anchors
        final var recordItem = recordItemBuilder.clprMaintenanceGenesis().build();
        final var manifestValue =
                recordItem.getClprContext().getClprEndpointManifestUpdate().getClprEndpointManifestValue();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprEndpointManifestRepository.findLatest())
                .isNotNull()
                .returns(1L, ClprEndpointManifest::getVersion)
                .returns(
                        DomainUtils.toBytes(manifestValue.getServiceAddress()), ClprEndpointManifest::getServiceAddress)
                .returns(List.of(), ClprEndpointManifest::getEndpoints);
        softly.assertThat(clprLedgerConfigurationRepository.findLatest())
                .isNotNull()
                .returns(1_000_000_000L, ClprLedgerConfiguration::getConfigurationTimestamp)
                .returns(1L, ClprLedgerConfiguration::getProtocolVersion)
                .satisfies(c -> softly.assertThat(c.getInitialTrustAnchor()).isEmpty())
                .satisfies(c -> softly.assertThat(c.getInitialTrustAnchorId()).isEmpty())
                .extracting(ClprLedgerConfiguration::getThrottle)
                .returns(100L, ClprThrottle::getMaxPeerEndpoints)
                .returns(0L, ClprThrottle::getMaxLocalEndpoints);
    }

    @Test
    void clprMaintenanceReconciledEndpointManifest() {
        // given -- one local endpoint with a serialized AccountID and no TLS certificate
        final var recordItem = recordItemBuilder.clprMaintenance().build();
        final var manifestValue =
                recordItem.getClprContext().getClprEndpointManifestUpdate().getClprEndpointManifestValue();
        final var endpoint = manifestValue.getEndpoints(0);

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        softly.assertThat(clprEndpointManifestRepository.findLatest())
                .isNotNull()
                .returns(2L, ClprEndpointManifest::getVersion)
                .returns(
                        List.of(ClprEndpoint.builder()
                                .accountId(DomainUtils.toBytes(endpoint.getAccountId()))
                                .serviceEndpoint(new ClprServiceEndpoint("127.0.0.1", 32000))
                                .tlsCertificate(new byte[0])
                                .build()),
                        ClprEndpointManifest::getEndpoints);
    }

    @Test
    void clprUpdateLedgerConfigurationInvalidTransaction() {
        final var recordItem = recordItemBuilder
                .clprUpdateLedgerConfiguration()
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();

        parseRecordItemAndCommit(recordItem);

        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprLedgerConfigurationRepository.findLatest()).isNull();
    }

    @Test
    void clprDoNotPersist() {
        // given - clpr objects are not persisted
        entityProperties.getPersist().setClpr(false);

        final var deleteChannelRecordItem =
                recordItemBuilder.clprDeleteChannel().build();
        final var createChannelRecordItem =
                recordItemBuilder.clprCreateChannel().build();
        final var deleteConnectorRecordItem =
                recordItemBuilder.clprDeleteConnector().build();
        final var endpointManifestRecordItem = recordItemBuilder
                .clprMaintenanceEndpointManifestAndLedgerConfiguration()
                .build();
        final var ledgerConfigRecordItem =
                recordItemBuilder.clprMaintenanceLedgerConfiguration().build();
        final var maintenanceRecordItem = recordItemBuilder.clprMaintenance().build();
        final var createConnectorRecordItem =
                recordItemBuilder.clprCreateConnector().build();
        final var submitBundleRecordItem = recordItemBuilder.clprSubmitBundle().build();

        // when
        parseRecordItemsAndCommit(List.of(
                deleteChannelRecordItem,
                createChannelRecordItem,
                deleteConnectorRecordItem,
                endpointManifestRecordItem,
                ledgerConfigRecordItem,
                maintenanceRecordItem,
                createConnectorRecordItem,
                submitBundleRecordItem));

        // then
        assertTransactionAndRecord(
                deleteChannelRecordItem.getTransactionBody(), deleteChannelRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                createChannelRecordItem.getTransactionBody(), createChannelRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                deleteConnectorRecordItem.getTransactionBody(), deleteConnectorRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                endpointManifestRecordItem.getTransactionBody(), endpointManifestRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                ledgerConfigRecordItem.getTransactionBody(), ledgerConfigRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                maintenanceRecordItem.getTransactionBody(), maintenanceRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                createConnectorRecordItem.getTransactionBody(), createConnectorRecordItem.getTransactionRecord());
        assertTransactionAndRecord(
                submitBundleRecordItem.getTransactionBody(), submitBundleRecordItem.getTransactionRecord());

        softly.assertThat(clprChannelRepository.count()).isZero();
        softly.assertThat(clprConnectorRepository.count()).isZero();
        softly.assertThat(clprEndpointManifestRepository.findLatest()).isNull();
        softly.assertThat(clprLedgerConfigurationRepository.findLatest()).isNull();
        softly.assertThat(clprMaintenanceRepository.count()).isZero();
        softly.assertThat(clprMessageRepository.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendWith(OutputCaptureExtension.class)
    void clprPartialLedgerConfigurationWithoutBaseline(boolean persistClpr, CapturedOutput output) {
        // given -- a partial singleton update with no baseline is a recoverable error, but only worth reporting when
        // CLPR is being persisted
        entityProperties.getPersist().setClpr(persistClpr);
        final var recordItem = recordItemBuilder
                .clprUpdateLedgerConfiguration()
                .recordItem(r -> r.clprContextBuilder()
                        .clprLedgerConfigurationUpdate(SingletonUpdateChange.newBuilder()
                                .setPartial(true)
                                .setClprLedgerConfigurationValue(
                                        com.hederahashgraph.api.proto.java.ClprLedgerConfiguration.newBuilder()
                                                .setProtocolVersion(2))
                                .build()))
                .build();

        // when
        parseRecordItemAndCommit(recordItem);

        // then
        assertTransactionAndRecord(recordItem.getTransactionBody(), recordItem.getTransactionRecord());
        softly.assertThat(clprLedgerConfigurationRepository.findLatest()).isNull();
        final var baselineMessage = "No clpr_ledger_configuration baseline found for partial singleton update";
        if (persistClpr) {
            softly.assertThat(output.getAll()).contains(baselineMessage);
        } else {
            softly.assertThat(output.getAll()).doesNotContain(baselineMessage);
        }
    }

    private RecordItem connectorUpdate(
            ByteString channelId,
            ClprConnectorKey connectorKey,
            com.hederahashgraph.api.proto.java.ClprConnector value) {
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setKey(MapChangeKey.newBuilder().setClprConnectorKey(connectorKey))
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(value))
                .build();
        return recordItemBuilder
                .clprSubmitBundle()
                .transactionBody(b -> b.setChannelId(channelId))
                .recordItem(r -> r.clprContextBuilder()
                        .clprChannels(List.of())
                        .clprConnectors(List.of(new StateChangeContext.ClprConnectorEntry(connectorKey, mapUpdate)))
                        .clprConnectorsRemoved(List.of())
                        .clprMessages(List.of()))
                .build();
    }

    private static MapUpdateChange partialClprChannelMapUpdate(
            ByteString channelId, com.hederahashgraph.api.proto.java.ClprChannel value) {
        return MapUpdateChange.newBuilder()
                .setPartial(true)
                .setKey(MapChangeKey.newBuilder().setProtoBytesKey(BytesValue.of(channelId)))
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(value))
                .build();
    }

    private static ContractID contractId(ContractIdType type, Entity entity) {
        final var numericId = entity.toEntityId().toContractID();
        return switch (type) {
            case NUMERIC -> numericId;
            case LONG_ZERO ->
                numericId.toBuilder()
                        .setEvmAddress(DomainUtils.fromBytes(DomainUtils.toEvmAddress(numericId)))
                        .build();
            case EVM_ALIAS ->
                numericId.toBuilder()
                        .setEvmAddress(DomainUtils.fromBytes(entity.getEvmAddress()))
                        .build();
        };
    }

    private enum ContractIdType {
        NUMERIC,
        LONG_ZERO,
        EVM_ALIAS
    }
}

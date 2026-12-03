// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PENDING_VALUE;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.CONTROL_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_REPLY_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessageReplyStatus.SUCCESS_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprConnectorMapUpdate;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.Range;
import com.google.protobuf.UnknownFieldSet;
import com.hedera.hapi.block.stream.output.protoc.MapChangeValue;
import com.hedera.hapi.block.stream.output.protoc.MapUpdateChange;
import com.hedera.hapi.block.stream.output.protoc.SingletonUpdateChange;
import com.hederahashgraph.api.proto.java.ClprConfigUpdate;
import com.hederahashgraph.api.proto.java.ClprConnectorKey;
import com.hederahashgraph.api.proto.java.ClprControlMessage;
import com.hederahashgraph.api.proto.java.ClprLedgerConfiguration;
import com.hederahashgraph.api.proto.java.ClprMessageKey;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import com.hederahashgraph.api.proto.java.ClprMessageReply;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import com.hederahashgraph.api.proto.java.ClprMessageValue;
import com.hederahashgraph.api.proto.java.ClprThrottles;
import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.Key;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.Timestamp;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.DomainBuilder;
import org.hiero.mirror.common.domain.RecordItemBuilder;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnectorStatus;
import org.hiero.mirror.common.domain.clpr.ClprControlConfiguration;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.ClprContext;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprConnectorEntry;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprMessageEntry;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.domain.EntityIdService;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
final class ClprStateChangeHandlerTest {

    private final DomainBuilder domainBuilder = new DomainBuilder();
    private final RecordItemBuilder recordItemBuilder = new RecordItemBuilder();

    @Mock
    private ClprContext clprContext;

    @Mock
    private ClprEndpointManifestService clprEndpointManifestService;

    @Mock
    private ClprLedgerConfigurationService clprLedgerConfigurationService;

    @Mock
    private EntityIdService entityIdService;

    @Mock
    private EntityListener entityListener;

    @Mock
    private RecordItem recordItem;

    @InjectMocks
    private ClprStateChangeHandler clprStateChangeHandler;

    @Test
    void processUnsuccessfulIsNoOp() {
        // given
        final var failed = recordItemBuilder
                .clprSubmitBundle()
                .status(ResponseCodeEnum.INVALID_TRANSACTION)
                .build();
        assertThat(failed.isSuccessful()).isFalse();
        assertThat(failed.getClprContext().getClprChannels()).isNotEmpty();

        // when
        clprStateChangeHandler.process(failed);

        // then
        verifyNoInteractions(entityListener, clprEndpointManifestService, clprLedgerConfigurationService);
    }

    @Test
    void processNoClprStateIsNoOp() {
        // given -- the overwhelming majority of ContractCall/EthereumTransaction calls
        mockEmptyClprState();

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verifyNoInteractions(entityListener);
    }

    @Test
    void processChannel(CapturedOutput output) {
        // given
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE)
                .setNextMessageId(4)
                .setAckedMessageId(2)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(channelId, ClprChannel::getChannelId)
                .returns(4L, ClprChannel::getNextMessageId)
                .returns(2L, ClprChannel::getAckedMessageId)
                .returns(null, ClprChannel::getEndpointManifestProofTimestamp)
                .returns(false, ClprChannel::getPeerManifestRecovered)
                .returns(Range.atLeast(0L), ClprChannel::getTimestampRange);
        assertThat(output.getAll()).doesNotContain("ClprChannel state change unexpectedly clears nullable fields");
    }

    @Test
    void processChannelUnknownStatus() {
        // given -- an UNRECOGNIZED status (future protocol value) is preserved as its raw wire number, not dropped
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setStatusValue(99)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(channelId, ClprChannel::getChannelId)
                .returns(99, ClprChannel::getStatus);
    }

    @Test
    void processChannelPendingStatus(CapturedOutput output) {
        // given -- PENDING is not expected in the current channel lifecycle, but is still a valid protobuf enum value
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.PENDING)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(channelId, ClprChannel::getChannelId)
                .returns(PENDING_VALUE, ClprChannel::getStatus);
        assertThat(output.getAll())
                .contains("Recoverable error. ClprChannel state change unexpectedly reverted to PENDING status");
    }

    @Test
    void processChannelStatusTooLargeForSmallint(CapturedOutput output) {
        // given -- a raw wire number too large for the smallint column is clamped rather than failing the insert
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setStatusValue(100_000)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(channelId, ClprChannel::getChannelId)
                .returns((int) Short.MAX_VALUE, ClprChannel::getStatus);
        assertThat(output.getAll()).contains("ClprChannel status 100000 exceeds smallint range");
    }

    @Test
    void processChannelWithPeerThrottlesAndEndpointManifest() {
        // given
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var endpointAccountId = domainBuilder.bytes(32);
        final var tlsCertificate = domainBuilder.bytes(64);
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE)
                .setPeerThrottles(ClprThrottles.newBuilder()
                        .setMaxMessagesPerBundle(10)
                        .setMaxMessagePayloadBytes(1024)
                        .setMaxGasPerMessage(100_000L)
                        .setMaxQueueDepth(50)
                        .setMaxSyncBytes(1_000_000L)
                        .setMaxLocalEndpoints(5)
                        .setMaxPeerEndpoints(5))
                .setEndpointManifest(com.hederahashgraph.api.proto.java.ClprEndpointManifest.newBuilder()
                        .addEndpoints(com.hederahashgraph.api.proto.java.ClprEndpoint.newBuilder()
                                .setServiceEndpoint(com.hederahashgraph.api.proto.java.ClprServiceEndpoint.newBuilder()
                                        .setIpAddress("10.0.0.1")
                                        .setPort(50211))
                                .setTlsCertificate(DomainUtils.fromBytes(tlsCertificate))
                                .setAccountId(DomainUtils.fromBytes(endpointAccountId))))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .satisfies(channel -> assertThat(channel.getPeerThrottle())
                        .returns(10L, ClprThrottle::getMaxMessagesPerBundle)
                        .returns(1024L, ClprThrottle::getMaxMessagePayloadBytes)
                        .returns(100_000L, ClprThrottle::getMaxGasPerMessage)
                        .returns(50L, ClprThrottle::getMaxQueueDepth)
                        .returns(1_000_000L, ClprThrottle::getMaxSyncBytes)
                        .returns(5L, ClprThrottle::getMaxLocalEndpoints)
                        .returns(5L, ClprThrottle::getMaxPeerEndpoints))
                .satisfies(channel -> assertThat(channel.getEndpointManifest())
                        .singleElement()
                        .returns(tlsCertificate, ClprEndpoint::getTlsCertificate)
                        .returns(endpointAccountId, ClprEndpoint::getAccountId));
    }

    @Test
    void processChannelPeerConfigTimestamp() {
        // given -- the incoming peer's ledger-configuration timestamp, which consensus uses to order config
        // updates (strictly increasing per Channel), must be mapped onto the channel rather than dropped
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var peerConfigTimestamp = Timestamp.newBuilder()
                .setSeconds(1_700_000_000L)
                .setNanos(987_654_321)
                .build();
        final var clprChannelValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setPeerConfigTimestamp(peerConfigTimestamp)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(
                        DomainUtils.fromBytes(channelId), clprChannelMapUpdate(clprChannelValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(DomainUtils.timestampInNanosMax(peerConfigTimestamp), ClprChannel::getPeerConfigTimestamp);
    }

    @Test
    void processChannelFullUpdateAlwaysHistorizes() {
        // given -- a full update (partial=false) can't tell us which field actually changed, so it must always
        // historize even when only counter-type fields (next_message_id, acked_message_id) are set
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var fullValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId))
                .setNextMessageId(6)
                .setAckedMessageId(3)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(fullValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue()).returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @Test
    void processChannelPartialCounterOnlyDoesNotHistorizeAndLeavesOtherFieldsAbsent(CapturedOutput output) {
        // given -- a partial update touching only counter-type fields (next_message_id, acked_message_id) must not
        // historize, and every field absent from the partial must be left unset so the merge/upsert layer carries
        // the existing value forward instead of overwriting it with a default
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setNextMessageId(6)
                .setAckedMessageId(3)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(6L, ClprChannel::getNextMessageId)
                .returns(3L, ClprChannel::getAckedMessageId)
                .returns(null, ClprChannel::getEndpointManifest)
                .returns(null, ClprChannel::getEndpointManifestProofTimestamp)
                .returns(null, ClprChannel::getPeerManifestRecovered)
                .returns(null, ClprChannel::getStatus)
                .returns(null, ClprChannel::getTimestampRange);
        assertThat(output.getAll()).doesNotContain("ClprChannel state change unexpectedly clears nullable fields");
    }

    @Test
    void processChannelPartialClearedEndpointManifest() {
        // An explicit clear resets the endpoint list rather than preserving the previous list.
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final var consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .addClearedFields(com.hederahashgraph.api.proto.java.ClprChannel.ENDPOINT_MANIFEST_FIELD_NUMBER)
                .setValue(MapChangeValue.newBuilder()
                        .setClprChannelValue(com.hederahashgraph.api.proto.java.ClprChannel.getDefaultInstance()))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        clprStateChangeHandler.process(recordItem);

        final var captor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue())
                .returns(List.of(), ClprChannel::getEndpointManifest)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @Test
    void processChannelPartialStatusChangeHistorizes() {
        // given -- a partial update touching status (not a counter field) must historize
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.PAUSED)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue()).returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @Test
    void processChannelEndpointManifestVersionAboveSignedRangeIsClamped(CapturedOutput output) {
        // given -- endpoint_manifest_version is the peer's cached manifest version, so a uint64 above the signed
        // bigint range is clamped and logged instead of being stored as a negative number
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setEndpointManifestVersion(-1L)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue()).returns(Long.MAX_VALUE, ClprChannel::getEndpointManifestVersion);
        assertThat(output.getAll())
                .contains("ClprChannel endpoint_manifest_version 18446744073709551615 exceeds the signed bigint range");
    }

    @Test
    void processChannelPartialPeerConfigTimestampHistorizes() {
        // given -- a partial update touching only peer_config_timestamp (not a counter field) must historize, since
        // it tracks the peer's ledger configuration rather than per-message traffic
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var peerConfigTimestamp =
                Timestamp.newBuilder().setSeconds(1_700_000_000L).setNanos(1).build();
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setPeerConfigTimestamp(peerConfigTimestamp)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(DomainUtils.timestampInNanosMax(peerConfigTimestamp), ClprChannel::getPeerConfigTimestamp)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processChannelPartialManifestRecoveryMetadataHistorizes(boolean proofTimestampOnly) {
        // given
        mockEmptyClprState();
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var proofTimestamp =
                Timestamp.newBuilder().setSeconds(200L).setNanos(123).build();
        final var value = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder();
        if (proofTimestampOnly) {
            value.setEndpointManifestProofTimestamp(proofTimestamp);
        } else {
            value.setPeerManifestRecovered(true);
        }
        final var update = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(value))
                .build();
        when(clprContext.getClprChannels()).thenReturn(List.of(new ClprChannelEntry(channelId, update)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue())
                .returns(
                        proofTimestampOnly ? DomainUtils.timestampInNanosMax(proofTimestamp) : null,
                        ClprChannel::getEndpointManifestProofTimestamp)
                .returns(proofTimestampOnly ? null : true, ClprChannel::getPeerManifestRecovered)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @Test
    void processChannelPartialClearedPeerManifestRecovered() {
        // given -- false is an explicit scalar default rather than an omitted update.
        mockEmptyClprState();
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var update = MapUpdateChange.newBuilder()
                .setPartial(true)
                .addClearedFields(com.hederahashgraph.api.proto.java.ClprChannel.PEER_MANIFEST_RECOVERED_FIELD_NUMBER)
                .setValue(MapChangeValue.newBuilder()
                        .setClprChannelValue(com.hederahashgraph.api.proto.java.ClprChannel.getDefaultInstance()))
                .build();
        when(clprContext.getClprChannels()).thenReturn(List.of(new ClprChannelEntry(channelId, update)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(captor.capture());
        assertThat(captor.getValue())
                .returns(false, ClprChannel::getPeerManifestRecovered)
                .returns(null, ClprChannel::getEndpointManifestProofTimestamp)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
    }

    @Test
    void processChannelPartialClearedFieldHistorizesWithDefaultValue(CapturedOutput output) {
        // given -- trust_anchor explicitly cleared (not just omitted) in an otherwise counter-only partial update
        // must historize, and the cleared field must be set to its proto default rather than left absent
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setNextMessageId(7)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .addClearedFields(com.hederahashgraph.api.proto.java.ClprChannel.TRUST_ANCHOR_FIELD_NUMBER)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(7L, ClprChannel::getNextMessageId)
                .returns(new byte[0], ClprChannel::getTrustAnchor)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
        assertThat(output.getAll()).doesNotContain("ClprChannel state change unexpectedly clears nullable fields");
    }

    @ParameterizedTest
    @ValueSource(
            ints = {
                com.hederahashgraph.api.proto.java.ClprChannel.ENDPOINT_MANIFEST_PROOF_TIMESTAMP_FIELD_NUMBER,
                com.hederahashgraph.api.proto.java.ClprChannel.LAST_CONFIG_TIMESTAMP_FIELD_NUMBER,
                com.hederahashgraph.api.proto.java.ClprChannel.PEER_CONFIG_TIMESTAMP_FIELD_NUMBER,
                com.hederahashgraph.api.proto.java.ClprChannel.PEER_THROTTLES_FIELD_NUMBER
            })
    void processChannelPartialClearedNullableField(int fieldNumber, CapturedOutput output) {
        // given
        mockEmptyClprState();
        final var channelId = domainBuilder.bytes(32);
        final long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var partialValue = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setNextMessageId(7)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .addClearedFields(fieldNumber)
                .setValue(MapChangeValue.newBuilder().setClprChannelValue(partialValue))
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(new ClprChannelEntry(DomainUtils.fromBytes(channelId), mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(channelId, ClprChannel::getChannelId)
                .returns(7L, ClprChannel::getNextMessageId)
                .returns(null, ClprChannel::getEndpointManifestProofTimestamp)
                .returns(null, ClprChannel::getLastConfigTimestamp)
                .returns(null, ClprChannel::getPeerConfigTimestamp)
                .returns(null, ClprChannel::getPeerThrottle)
                .returns(Range.atLeast(consensusTimestamp), ClprChannel::getTimestampRange);
        assertThat(output.getAll())
                .contains("Recoverable error. ClprChannel state change unexpectedly clears nullable fields: ["
                        + fieldNumber + "]");
    }

    @ParameterizedTest
    @EnumSource(
            value = TransactionType.class,
            names = {"CLPRCREATECHANNEL", "CLPRDELETECHANNEL", "CLPRCREATECONNECTOR", "CLPRDELETECONNECTOR"})
    void processSkipsSelfProcessedType(TransactionType transactionType) {
        // given
        final var realRecordItem = switch (transactionType) {
            case CLPRCREATECHANNEL -> recordItemBuilder.clprCreateChannel().build();
            case CLPRDELETECHANNEL -> recordItemBuilder.clprDeleteChannel().build();
            case CLPRCREATECONNECTOR -> recordItemBuilder.clprCreateConnector().build();
            case CLPRDELETECONNECTOR -> recordItemBuilder.clprDeleteConnector().build();
            default -> throw new IllegalArgumentException("Unexpected transaction type: " + transactionType);
        };
        final var realClprContext = realRecordItem.getClprContext();
        assertThat(realRecordItem.isSuccessful()).isTrue();
        assertThat(realRecordItem.getTransactionType()).isEqualTo(transactionType.getProtoId());
        assertThat(realClprContext).isNotNull();
        assertThat(realClprContext.getClprChannels().size()
                        + realClprContext.getClprConnectors().size()
                        + realClprContext.getClprConnectorsRemoved().size())
                .isPositive();

        // when
        clprStateChangeHandler.process(realRecordItem);

        // then
        verifyNoInteractions(entityListener, clprEndpointManifestService, clprLedgerConfigurationService);
    }

    @Test
    void processMultipleChannels() {
        // given -- a batch/hook-aggregated parent can touch more than one channel in a single transaction
        mockEmptyClprState();
        final var channelId1 = domainBuilder.bytes(32);
        final var channelId2 = domainBuilder.bytes(32);
        final var clprChannelValue1 = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId1))
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE)
                .build();
        final var clprChannelValue2 = com.hederahashgraph.api.proto.java.ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(channelId2))
                .setStatus(com.hederahashgraph.api.proto.java.ClprChannelStatus.ACTIVE)
                .build();
        when(clprContext.getClprChannels())
                .thenReturn(List.of(
                        new ClprChannelEntry(
                                DomainUtils.fromBytes(channelId1), clprChannelMapUpdate(clprChannelValue1)),
                        new ClprChannelEntry(
                                DomainUtils.fromBytes(channelId2), clprChannelMapUpdate(clprChannelValue2))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener, times(2)).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getAllValues())
                .extracting(ClprChannel::getChannelId)
                .containsExactlyInAnyOrder(channelId1, channelId2);
    }

    @Test
    void processMessages() {
        // given
        mockEmptyClprState();
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);

        final var dataKey = ClprMessageKey.newBuilder()
                .setChannelId(channelId)
                .setMessageId(1)
                .build();
        final var dataRunningHash = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var sender = DomainUtils.fromBytes(domainBuilder.bytes(20));
        final var targetApplication = DomainUtils.fromBytes(domainBuilder.bytes(20));
        final var messageData = DomainUtils.fromBytes(domainBuilder.bytes(16));
        final var dataValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(dataRunningHash)
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessage(com.hederahashgraph.api.proto.java.ClprMessage.newBuilder()
                                .setConnectorId(connectorId)
                                .setSender(sender)
                                .setTargetApplication(targetApplication)
                                .setMessageData(messageData)))
                .build();

        final var replyKey = ClprMessageKey.newBuilder()
                .setChannelId(channelId)
                .setMessageId(2)
                .build();
        final var replyRunningHash = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var replyData = DomainUtils.fromBytes(domainBuilder.bytes(16));
        final var replyValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(replyRunningHash)
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessageReply(ClprMessageReply.newBuilder()
                                .setMessageId(1)
                                .setStatus(ClprMessageReplyStatus.SUCCESS)
                                .setMessageReplyData(replyData)))
                .build();

        final var controlKey = ClprMessageKey.newBuilder()
                .setChannelId(channelId)
                .setMessageId(3)
                .build();
        final var controlRunningHash = DomainUtils.fromBytes(domainBuilder.bytes(32));
        // Deliberately different from consensusTimestamp -- the control configuration's own timestamp must not be
        // confused with the enclosing message's consensus/enqueue timestamp.
        final var configTimestamp = Timestamp.newBuilder()
                .setSeconds(1_700_000_000L)
                .setNanos(123_456_789)
                .build();
        final var controlValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(controlRunningHash)
                .setPayload(ClprMessagePayload.newBuilder()
                        .setControl(ClprControlMessage.newBuilder()
                                .setConfigUpdate(ClprConfigUpdate.newBuilder()
                                        .setConfiguration(ClprLedgerConfiguration.newBuilder()
                                                .setProtocolVersion(1)
                                                .setChainId("hedera:mainnet")
                                                .setTimestamp(configTimestamp)
                                                .setThrottles(ClprThrottles.newBuilder()
                                                        .setMaxMessagesPerBundle(100))))))
                .build();

        // No oneof variant set; must be skipped rather than persisted
        final var unexpectedKey = ClprMessageKey.newBuilder()
                .setChannelId(channelId)
                .setMessageId(4)
                .build();
        final var unexpectedValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(ClprMessagePayload.newBuilder())
                .build();

        when(clprContext.getClprMessages())
                .thenReturn(List.of(
                        new ClprMessageEntry(dataKey, dataValue),
                        new ClprMessageEntry(replyKey, replyValue),
                        new ClprMessageEntry(controlKey, controlValue),
                        new ClprMessageEntry(unexpectedKey, unexpectedValue)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener, times(3)).onClprMessage(messageCaptor.capture());
        final var messages = messageCaptor.getAllValues();
        assertThat(messages)
                .hasSize(3)
                .anySatisfy(message -> assertThat(message)
                        .returns(DomainUtils.toBytes(channelId), ClprMessage::getChannelId)
                        .returns(1L, ClprMessage::getMessageId)
                        .returns(MESSAGE_FIELD_NUMBER, ClprMessage::getMessageType)
                        .returns(DomainUtils.toBytes(connectorId), ClprMessage::getConnectorId)
                        .returns(DomainUtils.toBytes(sender), ClprMessage::getSender)
                        .returns(DomainUtils.toBytes(targetApplication), ClprMessage::getTargetApplication)
                        .returns(DomainUtils.toBytes(messageData), ClprMessage::getMessageData)
                        .returns(DomainUtils.toBytes(dataRunningHash), ClprMessage::getRunningHash))
                .anySatisfy(message -> assertThat(message)
                        .returns(2L, ClprMessage::getMessageId)
                        .returns(MESSAGE_REPLY_FIELD_NUMBER, ClprMessage::getMessageType)
                        .returns(1L, ClprMessage::getReplyToMessageId)
                        .returns(SUCCESS_VALUE, ClprMessage::getReplyStatus)
                        .returns(DomainUtils.toBytes(replyData), ClprMessage::getMessageData)
                        .returns(null, ClprMessage::getConnectorId))
                .anySatisfy(message -> assertThat(message)
                        .returns(3L, ClprMessage::getMessageId)
                        .returns(CONTROL_FIELD_NUMBER, ClprMessage::getMessageType)
                        .satisfies(m -> assertThat(
                                        m.getControlMessage().getConfigUpdate().getConfiguration())
                                .returns(1L, ClprControlConfiguration::getProtocolVersion)
                                .returns("hedera:mainnet", ClprControlConfiguration::getChainId)
                                .returns(
                                        DomainUtils.timestampInNanosMax(configTimestamp),
                                        ClprControlConfiguration::getTimestamp)
                                .returns(
                                        100L,
                                        configuration ->
                                                configuration.getThrottle().getMaxMessagesPerBundle())));
        assertThat(DomainUtils.timestampInNanosMax(configTimestamp)).isNotEqualTo(consensusTimestamp);

        verify(entityListener, never()).onClprMessage(argThat(m -> m.getMessageId() == 4));
    }

    @Test
    void processMessageControlUnexpectedPayloadCase() {
        // given -- CONTROL payload set, but its own nested oneof is unset (future protocol value); the row must
        // still be persisted, with a null control message
        mockEmptyClprState();
        final var key = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var value = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(ClprMessagePayload.newBuilder().setControl(ClprControlMessage.newBuilder()))
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(key, value)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verify(entityListener)
                .onClprMessage(argThat(m -> m.getMessageId() == 1
                        && m.getMessageType() == CONTROL_FIELD_NUMBER
                        && m.getControlMessage() == null
                        && Arrays.equals(
                                m.getRunningHash(), DomainUtils.toBytes(value.getRunningHashAfterProcessing()))));
    }

    @Test
    void processMessageControlAbsentConfiguration() {
        // given -- a ConfigUpdate without an enclosed configuration is a valid protocol case (the consensus-node
        // bundle validator accepts and ignores it); absence must be preserved, not collapsed into a default-valued
        // ClprControlConfiguration
        mockEmptyClprState();
        final var key = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var value = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(ClprMessagePayload.newBuilder()
                        .setControl(ClprControlMessage.newBuilder().setConfigUpdate(ClprConfigUpdate.newBuilder())))
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(key, value)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener).onClprMessage(messageCaptor.capture());
        assertThat(messageCaptor
                        .getValue()
                        .getControlMessage()
                        .getConfigUpdate()
                        .getConfiguration())
                .isNull();
    }

    @Test
    void processMessageUnknownReplyStatus() {
        // given -- an UNRECOGNIZED reply status (future protocol value) is preserved as its raw wire number, not
        // dropped
        mockEmptyClprState();
        final var replyKey = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var replyValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessageReply(
                                ClprMessageReply.newBuilder().setMessageId(0).setStatusValue(99)))
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(replyKey, replyValue)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener).onClprMessage(messageCaptor.capture());
        assertThat(messageCaptor.getValue())
                .returns(MESSAGE_REPLY_FIELD_NUMBER, ClprMessage::getMessageType)
                .returns(99, ClprMessage::getReplyStatus);
    }

    @Test
    void processMessageReplyStatusTooLargeForSmallint(CapturedOutput output) {
        // given -- a raw wire number too large for the smallint column is clamped rather than failing the insert
        mockEmptyClprState();
        final var replyKey = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var replyValue = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(ClprMessagePayload.newBuilder()
                        .setMessageReply(
                                ClprMessageReply.newBuilder().setMessageId(0).setStatusValue(100_000)))
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(replyKey, replyValue)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener).onClprMessage(messageCaptor.capture());
        assertThat(messageCaptor.getValue())
                .returns(MESSAGE_REPLY_FIELD_NUMBER, ClprMessage::getMessageType)
                .returns((int) Short.MAX_VALUE, ClprMessage::getReplyStatus);
        assertThat(output.getAll()).contains("ClprMessageReply status 100000 exceeds smallint range");
    }

    @Test
    void processMessageUnknownPayloadCase() {
        // given -- a future payload variant (unknown oneof field) is preserved via its raw field number rather than
        // dropped, mirroring RecordItem.parseTransactionType()'s fallback for an unknown transaction type
        mockEmptyClprState();
        final var key = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var unknownPayload = ClprMessagePayload.newBuilder()
                .mergeUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(
                                99,
                                UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                        .build())
                .build();
        final var value = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(unknownPayload)
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(key, value)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener).onClprMessage(messageCaptor.capture());
        assertThat(messageCaptor.getValue()).returns(99, ClprMessage::getMessageType);
    }

    @Test
    void processMessageUnknownPayloadCaseTooLargeForSmallint(CapturedOutput output) {
        // given -- an unknown oneof field number too large for the smallint column must be dropped rather than
        // failing the insert, since there's no in-range value left to represent it
        mockEmptyClprState();
        final var key = ClprMessageKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setMessageId(1)
                .build();
        final var unknownPayload = ClprMessagePayload.newBuilder()
                .mergeUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(
                                40_000,
                                UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                        .build())
                .build();
        final var value = ClprMessageValue.newBuilder()
                .setRunningHashAfterProcessing(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setPayload(unknownPayload)
                .build();
        when(clprContext.getClprMessages()).thenReturn(List.of(new ClprMessageEntry(key, value)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verifyNoInteractions(entityListener);
        assertThat(output.getAll()).contains("Encountered out-of-range CLPR message type 40000");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processConnectors(boolean evmAddress) {
        // given -- an update for one connector and a removal for a different connector in the same transaction.
        // A single connector key can never appear in both getClprConnectors() and getClprConnectorsRemoved() for
        // the same transaction -- consensus-node collapses same-key put/remove pairs into a single net state
        // change before StateChanges is ever populated (see CLPR_QA.md).
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);

        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var patchedConnectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorContractId = domainBuilder.entityNum(2500L);
        final var connectorContract = evmAddress
                ? ContractID.newBuilder()
                        .setEvmAddress(DomainUtils.fromBytes(domainBuilder.evmAddress()))
                        .build()
                : connectorContractId.toContractID();
        when(entityIdService.lookup(connectorContract)).thenReturn(Optional.of(connectorContractId));
        final var adminKey = Key.newBuilder()
                .setEd25519(DomainUtils.fromBytes(domainBuilder.key()))
                .build();
        final var patchedConnectorValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(patchedConnectorId)
                .setConnectorContract(connectorContract)
                .setAdminKey(adminKey)
                .setLockedStake(90_000_000L)
                .setSlashCount(1)
                .setInFlightMessageCount(1)
                .build();
        final var patchedConnectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(patchedConnectorId)
                .build();

        final var removedConnectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var removedConnectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(removedConnectorId)
                .build();

        when(clprContext.getClprConnectors())
                .thenReturn(List.of(
                        new ClprConnectorEntry(patchedConnectorKey, clprConnectorMapUpdate(patchedConnectorValue))));
        when(clprContext.getClprConnectorsRemoved()).thenReturn(List.of(removedConnectorKey));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener, times(2)).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getAllValues())
                .hasSize(2)
                .anySatisfy(connector -> assertThat(connector)
                        .returns(DomainUtils.toBytes(channelId), ClprConnector::getChannelId)
                        .returns(DomainUtils.toBytes(patchedConnectorId), ClprConnector::getConnectorId)
                        .returns(connectorContractId, ClprConnector::getConnectorContractId)
                        .returns(adminKey.toByteArray(), ClprConnector::getAdminKey)
                        .returns(90_000_000L, ClprConnector::getLockedStake)
                        .returns(1L, ClprConnector::getSlashCount)
                        .returns(1L, ClprConnector::getInFlightMessageCount)
                        .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange)
                        .returns(null, ClprConnector::getStatus))
                .anySatisfy(connector -> assertThat(connector)
                        .returns(DomainUtils.toBytes(channelId), ClprConnector::getChannelId)
                        .returns(DomainUtils.toBytes(removedConnectorId), ClprConnector::getConnectorId)
                        .returns(null, ClprConnector::getLockedStake)
                        .returns(null, ClprConnector::getSlashCount)
                        .returns(ClprConnectorStatus.DELETED, ClprConnector::getStatus)
                        .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange));
    }

    @Test
    void processConnectorUnresolvedContract() {
        // given
        mockEmptyClprState();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .setConnectorId(DomainUtils.fromBytes(domainBuilder.bytes(32)))
                .build();
        final var contractId = ContractID.newBuilder()
                .setEvmAddress(DomainUtils.fromBytes(domainBuilder.evmAddress()))
                .build();
        final var value = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setConnectorContract(contractId)
                .setInFlightMessageCount(2)
                .build();
        when(clprContext.getClprConnectors())
                .thenReturn(List.of(new ClprConnectorEntry(connectorKey, clprConnectorMapUpdate(value))));
        when(entityIdService.lookup(contractId)).thenReturn(Optional.empty());

        // when
        clprStateChangeHandler.process(recordItem);

        // then -- persist EntityId.EMPTY rather than leaving the not-null column unset
        final var captor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(captor.capture());
        assertThat(captor.getValue())
                .returns(EntityId.EMPTY, ClprConnector::getConnectorContractId)
                .returns(2L, ClprConnector::getInFlightMessageCount);
    }

    @Test
    void processConnectorSlashCountUint32Widening() {
        // given -- -1 is uint32 max; a plain (long) cast would sign-extend it to -1 instead of 4294967295
        mockEmptyClprState();
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .setSlashCount(-1)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        when(clprContext.getClprConnectors())
                .thenReturn(List.of(new ClprConnectorEntry(connectorKey, clprConnectorMapUpdate(connectorValue))));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue()).returns(4_294_967_295L, ClprConnector::getSlashCount);
    }

    @Test
    void processConnectorFullUpdateAlwaysHistorizes() {
        // given -- a full update (partial=false) can't tell us which field actually changed, so it must always
        // historize even when only counter-type fields (locked_stake, in_flight_message_count) are set
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var fullValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .setLockedStake(80_000_000L)
                .setInFlightMessageCount(2)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(fullValue))
                .build();
        when(clprContext.getClprConnectors()).thenReturn(List.of(new ClprConnectorEntry(connectorKey, mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(80_000_000L, ClprConnector::getLockedStake)
                .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange);
    }

    @Test
    void processConnectorPartialCounterOnlyDoesNotHistorizeAndLeavesOtherFieldsAbsent() {
        // given -- a partial update touching only in_flight_message_count must not historize, and admin_key and
        // locked_stake -- absent from the partial -- must be left unset
        mockEmptyClprState();
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var partialValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setInFlightMessageCount(2)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(partialValue))
                .build();
        when(clprContext.getClprConnectors()).thenReturn(List.of(new ClprConnectorEntry(connectorKey, mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(null, ClprConnector::getLockedStake)
                .returns(2L, ClprConnector::getInFlightMessageCount)
                .returns(null, ClprConnector::getAdminKey)
                .returns(null, ClprConnector::getTimestampRange);
    }

    @Test
    void processConnectorPartialAdminKeyChangeHistorizes() {
        // given -- a partial update touching admin_key (not a counter field) must historize
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var adminKey = Key.newBuilder()
                .setEd25519(DomainUtils.fromBytes(domainBuilder.key()))
                .build();
        final var partialValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setAdminKey(adminKey)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(partialValue))
                .build();
        when(clprContext.getClprConnectors()).thenReturn(List.of(new ClprConnectorEntry(connectorKey, mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(adminKey.toByteArray(), ClprConnector::getAdminKey)
                .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange);
    }

    @Test
    void processConnectorPartialLockedStakeChangeHistorizes() {
        // given -- a partial update touching only locked_stake must historize
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var partialValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setLockedStake(80_000_000L)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(partialValue))
                .build();
        when(clprContext.getClprConnectors()).thenReturn(List.of(new ClprConnectorEntry(connectorKey, mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(80_000_000L, ClprConnector::getLockedStake)
                .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange);
    }

    @Test
    void processConnectorPartialSlashCountChangeHistorizes() {
        // given -- a partial update touching slash_count must historize
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);
        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var partialValue = com.hederahashgraph.api.proto.java.ClprConnector.newBuilder()
                .setLockedStake(70_000_000L)
                .setSlashCount(2)
                .build();
        final var connectorKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        final var mapUpdate = MapUpdateChange.newBuilder()
                .setPartial(true)
                .setValue(MapChangeValue.newBuilder().setClprConnectorValue(partialValue))
                .build();
        when(clprContext.getClprConnectors()).thenReturn(List.of(new ClprConnectorEntry(connectorKey, mapUpdate)));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(70_000_000L, ClprConnector::getLockedStake)
                .returns(2L, ClprConnector::getSlashCount)
                .returns(Range.atLeast(consensusTimestamp), ClprConnector::getTimestampRange);
    }

    @Test
    void processRemovedConnector() {
        // given -- a plain removal; mergeClprConnector backfills from prior state
        mockEmptyClprState();
        long consensusTimestamp = domainBuilder.timestamp();
        when(recordItem.getConsensusTimestamp()).thenReturn(consensusTimestamp);

        final var channelId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var connectorId = DomainUtils.fromBytes(domainBuilder.bytes(32));
        final var removedKey = ClprConnectorKey.newBuilder()
                .setChannelId(channelId)
                .setConnectorId(connectorId)
                .build();
        when(clprContext.getClprConnectorsRemoved()).thenReturn(List.of(removedKey));

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getValue())
                .returns(ClprConnectorStatus.DELETED, ClprConnector::getStatus)
                .returns(null, ClprConnector::getLockedStake)
                .returns(null, ClprConnector::getSlashCount)
                .returns(null, ClprConnector::getConnectorContractId);
    }

    @Test
    void processRealClprSubmitBundle() {
        // given -- exercises the real ClprContext RecordItemBuilder.clprSubmitBundle() builds, not mocks
        final var realRecordItem = recordItemBuilder.clprSubmitBundle().build();
        final var realClprContext = realRecordItem.getClprContext();
        final var channelEntry = realClprContext.getClprChannel();
        final var connectorEntry = realClprContext.getClprConnector();
        final var removedConnectorKey =
                realClprContext.getClprConnectorsRemoved().getFirst();

        // when
        clprStateChangeHandler.process(realRecordItem);

        // then
        final var channelCaptor = ArgumentCaptor.forClass(ClprChannel.class);
        verify(entityListener).onClprChannel(channelCaptor.capture());
        assertThat(channelCaptor.getValue())
                .returns(DomainUtils.toBytes(channelEntry.channelId()), ClprChannel::getChannelId);

        final var messageCaptor = ArgumentCaptor.forClass(ClprMessage.class);
        verify(entityListener).onClprMessage(messageCaptor.capture());
        assertThat(messageCaptor.getValue()).returns(MESSAGE_FIELD_NUMBER, ClprMessage::getMessageType);

        final var connectorCaptor = ArgumentCaptor.forClass(ClprConnector.class);
        verify(entityListener, times(2)).onClprConnector(connectorCaptor.capture());
        assertThat(connectorCaptor.getAllValues())
                .hasSize(2)
                .anySatisfy(connector -> assertThat(connector)
                        .returns(
                                DomainUtils.toBytes(connectorEntry.key().getConnectorId()),
                                ClprConnector::getConnectorId)
                        .returns(null, ClprConnector::getStatus))
                .anySatisfy(connector -> assertThat(connector)
                        .returns(
                                DomainUtils.toBytes(removedConnectorKey.getConnectorId()),
                                ClprConnector::getConnectorId)
                        .returns(ClprConnectorStatus.DELETED, ClprConnector::getStatus));
    }

    @Test
    void processEndpointManifestFullUpdate() {
        // given
        mockEmptyClprState();
        final var serviceAddress = domainBuilder.bytes(20);
        final var value = com.hederahashgraph.api.proto.java.ClprEndpointManifest.newBuilder()
                .setVersion(3L)
                .setServiceAddress(DomainUtils.fromBytes(serviceAddress))
                .build();
        when(clprContext.getClprEndpointManifestUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setClprEndpointManifestValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(ClprEndpointManifest.class);
        verify(entityListener).onClprEndpointManifest(captor.capture());
        assertThat(captor.getValue())
                .returns(3L, ClprEndpointManifest::getVersion)
                .returns(serviceAddress, ClprEndpointManifest::getServiceAddress)
                .returns(List.of(), ClprEndpointManifest::getEndpoints);
        verify(clprEndpointManifestService).notify(captor.getValue());
        verifyNoInteractions(clprLedgerConfigurationService);
    }

    @Test
    void processEndpointManifestPartialMergesWithBaseline() {
        // given -- only version is set on the partial update; serviceAddress/endpoints carry forward from baseline
        mockEmptyClprState();
        final var baseline = domainBuilder.clprEndpointManifest().get();
        when(clprEndpointManifestService.lookup()).thenReturn(baseline);
        final var value = com.hederahashgraph.api.proto.java.ClprEndpointManifest.newBuilder()
                .setVersion(4L)
                .build();
        when(clprContext.getClprEndpointManifestUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setPartial(true)
                        .setClprEndpointManifestValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(ClprEndpointManifest.class);
        verify(entityListener).onClprEndpointManifest(captor.capture());
        assertThat(captor.getValue())
                .returns(4L, ClprEndpointManifest::getVersion)
                .returns(baseline.getServiceAddress(), ClprEndpointManifest::getServiceAddress)
                .returns(baseline.getEndpoints(), ClprEndpointManifest::getEndpoints);
    }

    @Test
    void processEndpointManifestPartialMissingBaselineDropped() {
        // given -- no baseline to merge against (shouldn't happen in practice since CLPR always emits a full update
        // before any partial one), so the update is dropped rather than persisted with missing fields
        mockEmptyClprState();
        when(clprEndpointManifestService.lookup()).thenReturn(null);
        final var value = com.hederahashgraph.api.proto.java.ClprEndpointManifest.newBuilder()
                .setVersion(4L)
                .build();
        when(clprContext.getClprEndpointManifestUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setPartial(true)
                        .setClprEndpointManifestValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verify(entityListener, never()).onClprEndpointManifest(any());
    }

    @Test
    void processLedgerConfigurationFullUpdate() {
        // given
        mockEmptyClprState();
        final var serviceAddress = domainBuilder.bytes(20);
        final var value = ClprLedgerConfiguration.newBuilder()
                .setTimestamp(Timestamp.newBuilder().setSeconds(1L))
                .setChainId("hedera:mainnet")
                .setProtocolVersion(1)
                .setServiceAddress(DomainUtils.fromBytes(serviceAddress))
                .build();
        when(clprContext.getClprLedgerConfigurationUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setClprLedgerConfigurationValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration.class);
        verify(entityListener).onClprLedgerConfiguration(captor.capture());
        assertThat(captor.getValue())
                .returns("hedera:mainnet", org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getChainId)
                .returns(
                        1_000_000_000L,
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getConfigurationTimestamp)
                .returns(1L, org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getProtocolVersion)
                .returns(serviceAddress, org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getServiceAddress)
                .returns(null, org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getThrottle);
        verify(clprLedgerConfigurationService).notify(captor.getValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processLedgerConfigurationPartialMergesWithBaseline(boolean clearTimestamp, CapturedOutput output) {
        // A chain ID migration preserves the timestamp; an unexpected clear is reported and ignored.
        mockEmptyClprState();
        final var baseline = domainBuilder.clprLedgerConfiguration().get();
        when(clprLedgerConfigurationService.lookup()).thenReturn(baseline);
        final var update = SingletonUpdateChange.newBuilder()
                .setPartial(true)
                .setClprLedgerConfigurationValue(
                        ClprLedgerConfiguration.newBuilder().setChainId("eip155:1"));
        if (clearTimestamp) {
            update.addClearedFields(ClprLedgerConfiguration.TIMESTAMP_FIELD_NUMBER);
        }
        when(clprContext.getClprLedgerConfigurationUpdate()).thenReturn(update.build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        final var captor = ArgumentCaptor.forClass(org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration.class);
        verify(entityListener).onClprLedgerConfiguration(captor.capture());
        assertThat(captor.getValue())
                .returns("eip155:1", org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getChainId)
                .returns(
                        baseline.getConfigurationTimestamp(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getConfigurationTimestamp)
                .returns(
                        baseline.getProtocolVersion(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getProtocolVersion)
                .returns(
                        baseline.getServiceAddress(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getServiceAddress)
                .returns(
                        baseline.getInitialTrustAnchor(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getInitialTrustAnchor)
                .returns(
                        baseline.getInitialTrustAnchorId(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getInitialTrustAnchorId)
                .returns(
                        baseline.getThrottle(),
                        org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration::getThrottle);
        if (clearTimestamp) {
            assertThat(output.getAll()).contains("unexpectedly clears configuration timestamp");
        } else {
            assertThat(output.getAll()).doesNotContain("unexpectedly clears configuration timestamp");
        }
    }

    @Test
    void processLedgerConfigurationFullMissingTimestamp(CapturedOutput output) {
        // given
        mockEmptyClprState();
        final var value = ClprLedgerConfiguration.newBuilder()
                .setChainId("hedera:mainnet")
                .build();
        when(clprContext.getClprLedgerConfigurationUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setClprLedgerConfigurationValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verify(entityListener, never()).onClprLedgerConfiguration(any());
        verifyNoInteractions(clprLedgerConfigurationService);
        assertThat(output.getAll()).contains("Missing CLPR ledger configuration timestamp");
    }

    @Test
    void processLedgerConfigurationPartialMissingBaselineDropped() {
        // given
        mockEmptyClprState();
        when(clprLedgerConfigurationService.lookup()).thenReturn(null);
        final var value =
                ClprLedgerConfiguration.newBuilder().setChainId("eip155:1").build();
        when(clprContext.getClprLedgerConfigurationUpdate())
                .thenReturn(SingletonUpdateChange.newBuilder()
                        .setPartial(true)
                        .setClprLedgerConfigurationValue(value)
                        .build());

        // when
        clprStateChangeHandler.process(recordItem);

        // then
        verify(entityListener, never()).onClprLedgerConfiguration(any());
    }

    private void mockEmptyClprState() {
        lenient().when(recordItem.isSuccessful()).thenReturn(true);
        lenient().when(recordItem.getClprContext()).thenReturn(clprContext);
        lenient().when(clprContext.getClprChannels()).thenReturn(List.of());
        lenient().when(clprContext.getClprMessages()).thenReturn(List.of());
        lenient().when(clprContext.getClprConnectors()).thenReturn(List.of());
        lenient().when(clprContext.getClprConnectorsRemoved()).thenReturn(List.of());
    }
}

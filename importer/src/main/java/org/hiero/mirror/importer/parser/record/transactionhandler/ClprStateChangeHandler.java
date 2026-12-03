// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprMessagePayload.CONTROL_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_FIELD_NUMBER;
import static com.hederahashgraph.api.proto.java.ClprMessagePayload.MESSAGE_REPLY_FIELD_NUMBER;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_CHANNEL_CONTEXT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST_PROOF_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST_VERSION;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_LAST_CONFIG_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_CONFIG_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_MANIFEST_RECOVERED;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_THROTTLES;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_SALT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_STATUS;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_TRUST_ANCHOR;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_TRUST_ANCHOR_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CONNECTOR_ADMIN_KEY;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CONNECTOR_CONNECTOR_CONTRACT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CONNECTOR_IN_FLIGHT_MESSAGE_COUNT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CONNECTOR_LOCKED_STAKE;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CONNECTOR_SLASH_COUNT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_ENDPOINT_MANIFEST_ENDPOINTS;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_ENDPOINT_MANIFEST_SERVICE_ADDRESS;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_ENDPOINT_MANIFEST_VERSION;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_CHAIN_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_INITIAL_TRUST_ANCHOR;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_INITIAL_TRUST_ANCHOR_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_PROTOCOL_VERSION;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_SERVICE_ADDRESS;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_THROTTLES;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_LEDGER_CONFIGURATION_TIMESTAMP;

import com.google.common.collect.Range;
import com.hedera.hapi.block.stream.output.protoc.SingletonUpdateChange;
import com.hederahashgraph.api.proto.java.ClprConnectorKey;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import jakarta.inject.Named;
import java.util.EnumSet;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprConfigUpdate;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprConnectorStatus;
import org.hiero.mirror.common.domain.clpr.ClprControlConfiguration;
import org.hiero.mirror.common.domain.clpr.ClprControlMessage;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration;
import org.hiero.mirror.common.domain.clpr.ClprMessage;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprConnectorEntry;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprMessageEntry;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.domain.EntityIdService;
import org.hiero.mirror.importer.parser.record.entity.EntityListener;
import org.hiero.mirror.importer.util.Utility;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Patches whatever CLPR Channel/Message/Connector/singleton state changes are present on a {@link RecordItem}.
 * Channel patches historize per {@link #channelHistorizes}; connector patches historize per
 * {@link #connectorHistorizes}. A partial singleton (endpoint manifest/ledger configuration) update is merged
 * against the last known full value via {@link #clprEndpointManifestService}/{@link #clprLedgerConfigurationService}.
 * Called generically from {@code EntityRecordItemListener} for every transaction; no-op when none of these fields
 * are present.
 */
@NullMarked
@Named
@RequiredArgsConstructor
public final class ClprStateChangeHandler {

    /**
     * Excluded from process() since their own handler already writes onClprChannel/onClprConnector directly.
     * CLPRMAINTENANCE and CLPRUPDATELEDGERCONFIGURATION aren't listed -- they only carry the singleton state
     * changes, which process() always handles generically.
     */
    private static final Set<TransactionType> SELF_PROCESSED_TYPES = EnumSet.of(
            TransactionType.CLPRDELETECHANNEL,
            TransactionType.CLPRDELETECONNECTOR,
            TransactionType.CLPRCREATECHANNEL,
            TransactionType.CLPRCREATECONNECTOR);

    private final ClprEndpointManifestService clprEndpointManifestService;
    private final ClprLedgerConfigurationService clprLedgerConfigurationService;
    private final EntityIdService entityIdService;
    private final EntityListener entityListener;

    public void process(RecordItem recordItem) {
        if (!recordItem.isSuccessful()) {
            return;
        }

        final var clprContext = recordItem.getClprContext();
        if (clprContext == null) {
            return;
        }

        final var transactionType = TransactionType.of(recordItem.getTransactionType());
        if (SELF_PROCESSED_TYPES.contains(transactionType)) {
            return;
        }

        final long consensusTimestamp = recordItem.getConsensusTimestamp();
        for (final var entry : clprContext.getClprChannels()) {
            final var builder = ClprStateChanges.populateFromStateChange(entry);
            if (channelHistorizes(entry)) {
                builder.timestampRange(Range.atLeast(consensusTimestamp));
            }
            entityListener.onClprChannel(builder.build());
        }

        for (final var entry : clprContext.getClprMessages()) {
            final var message = toMessage(entry, consensusTimestamp);
            if (message != null) {
                entityListener.onClprMessage(message);
            }
        }

        for (final var key : clprContext.getClprConnectorsRemoved()) {
            entityListener.onClprConnector(toRemovedConnector(key, consensusTimestamp));
        }

        for (final var entry : clprContext.getClprConnectors()) {
            entityListener.onClprConnector(toConnector(entry, consensusTimestamp));
        }

        final var endpointManifestUpdate = clprContext.getClprEndpointManifestUpdate();
        if (endpointManifestUpdate != null) {
            final var manifest = toEndpointManifest(endpointManifestUpdate, consensusTimestamp);
            if (manifest != null) {
                entityListener.onClprEndpointManifest(manifest);
                clprEndpointManifestService.notify(manifest);
            }
        }

        final var ledgerConfigurationUpdate = clprContext.getClprLedgerConfigurationUpdate();
        if (ledgerConfigurationUpdate != null) {
            final var configuration = toLedgerConfiguration(ledgerConfigurationUpdate, consensusTimestamp);
            if (configuration != null) {
                entityListener.onClprLedgerConfiguration(configuration);
                clprLedgerConfigurationService.notify(configuration);
            }
        }
    }

    private void applyConnectorFields(ClprConnector.ClprConnectorBuilder<?, ?> builder, ClprConnectorEntry entry) {
        final var mapUpdate = entry.mapUpdate();
        final var value = entry.value();

        if (CLPR_CONNECTOR_CONNECTOR_CONTRACT.isPresent(mapUpdate, value) && value.hasConnectorContract()) {
            builder.connectorContractId(ClprStateChanges.orZero(
                    entityIdService.lookup(value.getConnectorContract()).orElse(EntityId.EMPTY)));
        }
        if (CLPR_CONNECTOR_ADMIN_KEY.isPresent(mapUpdate, value)) {
            builder.adminKey(value.getAdminKey().toByteArray());
        }
        if (CLPR_CONNECTOR_LOCKED_STAKE.isPresent(mapUpdate, value)) {
            builder.lockedStake(value.getLockedStake());
        }
        if (CLPR_CONNECTOR_SLASH_COUNT.isPresent(mapUpdate, value)) {
            builder.slashCount(Integer.toUnsignedLong(value.getSlashCount()));
        }
        if (CLPR_CONNECTOR_IN_FLIGHT_MESSAGE_COUNT.isPresent(mapUpdate, value)) {
            builder.inFlightMessageCount(value.getInFlightMessageCount());
        }
    }

    // A full update (partial=false) can't tell us which field actually changed, so conservatively always historize
    // -- same as before hiero-ledger/hiero-consensus-node#27718. A partial update lists exactly the fields that
    // changed or were cleared, so historize iff one of them is outside the counter-type fields (next_message_id,
    // acked_message_id, sent_running_hash, received_message_id, received_running_hash) that churn on every message.
    private static boolean channelHistorizes(ClprChannelEntry entry) {
        final var mapUpdate = entry.mapUpdate();
        if (!mapUpdate.getPartial()) {
            return true;
        }

        final var value = entry.value();
        return CLPR_CHANNEL_STATUS.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_SALT.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_TRUST_ANCHOR.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_TRUST_ANCHOR_ID.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_CHANNEL_CONTEXT.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_ENDPOINT_MANIFEST_PROOF_TIMESTAMP.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_ENDPOINT_MANIFEST_VERSION.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_LAST_CONFIG_TIMESTAMP.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_PEER_CONFIG_TIMESTAMP.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_PEER_MANIFEST_RECOVERED.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_PEER_THROTTLES.isPresent(mapUpdate, value)
                || CLPR_CHANNEL_ENDPOINT_MANIFEST.isPresent(mapUpdate, value);
    }

    // A full update (partial=false) can't tell us which field actually changed, so conservatively always historize,
    // same as channelHistorizes. A partial update lists exactly the fields that changed or were cleared, so
    // historize iff one of them is outside in_flight_message_count, which churns on every message and has no
    // historical value. locked_stake and slash_count change rarely, so they historize.
    private static boolean connectorHistorizes(ClprConnectorEntry entry) {
        final var mapUpdate = entry.mapUpdate();
        if (!mapUpdate.getPartial()) {
            return true;
        }

        final var value = entry.value();
        return CLPR_CONNECTOR_CONNECTOR_CONTRACT.isPresent(mapUpdate, value)
                || CLPR_CONNECTOR_ADMIN_KEY.isPresent(mapUpdate, value)
                || CLPR_CONNECTOR_LOCKED_STAKE.isPresent(mapUpdate, value)
                || CLPR_CONNECTOR_SLASH_COUNT.isPresent(mapUpdate, value);
    }

    private ClprConnector toConnector(ClprConnectorEntry entry, long consensusTimestamp) {
        final var key = entry.key();
        final var channelId = DomainUtils.toBytes(key.getChannelId());
        final var connectorId = DomainUtils.toBytes(key.getConnectorId());

        final var builder = ClprConnector.builder().channelId(channelId).connectorId(connectorId);
        applyConnectorFields(builder, entry);
        if (connectorHistorizes(entry)) {
            builder.timestampRange(Range.atLeast(consensusTimestamp));
        }
        return builder.build();
    }

    private ClprControlConfiguration toControlConfiguration(
            com.hederahashgraph.api.proto.java.ClprLedgerConfiguration configuration) {
        final var configTimestamp =
                configuration.hasTimestamp() ? DomainUtils.timestampInNanosMax(configuration.getTimestamp()) : null;
        return ClprControlConfiguration.builder()
                .protocolVersion(Integer.toUnsignedLong(configuration.getProtocolVersion()))
                .chainId(configuration.getChainId())
                .serviceAddress(DomainUtils.toBytes(configuration.getServiceAddress()))
                .initialTrustAnchor(DomainUtils.toBytes(configuration.getInitialTrustAnchor()))
                .initialTrustAnchorId(DomainUtils.toBytes(configuration.getInitialTrustAnchorId()))
                .throttle(ClprThrottleConverter.from(configuration))
                .timestamp(configTimestamp)
                .build();
    }

    private @Nullable ClprControlMessage toControlMessage(
            com.hederahashgraph.api.proto.java.ClprControlMessage control, long consensusTimestamp) {
        return switch (control.getPayloadCase()) {
            case CONFIG_UPDATE -> {
                final var configUpdate = control.getConfigUpdate();
                final var configuration = configUpdate.hasConfiguration()
                        ? toControlConfiguration(configUpdate.getConfiguration())
                        : null;
                yield ClprControlMessage.builder()
                        .configUpdate(ClprConfigUpdate.builder()
                                .configuration(configuration)
                                .build())
                        .build();
            }
            default -> {
                // PAYLOAD_NOT_SET would indicate a future, not-yet-understood protocol version
                Utility.handleRecoverableError(
                        "Unexpected CLPR control message payload case {} at {}",
                        control.getPayloadCase(),
                        consensusTimestamp);
                yield null;
            }
        };
    }

    /**
     * Builds the full {@link ClprEndpointManifest} row for a singleton state change. A full update replaces every
     * field; a partial update only carries the fields that changed -- any other field is merged in from the last
     * known full value, since this is an append-only, no-history domain object and every write must be complete.
     */
    private @Nullable ClprEndpointManifest toEndpointManifest(SingletonUpdateChange update, long consensusTimestamp) {
        final var value = update.getClprEndpointManifestValue();
        if (!update.getPartial()) {
            return ClprEndpointManifest.builder()
                    .consensusTimestamp(consensusTimestamp)
                    .endpoints(ClprStateChanges.toEndpoints(value.getEndpointsList()))
                    .serviceAddress(DomainUtils.toBytes(value.getServiceAddress()))
                    .version(value.getVersion())
                    .build();
        }

        final var baseline = clprEndpointManifestService.lookup();
        if (baseline == null) {
            Utility.handleRecoverableError(
                    "No clpr_endpoint_manifest baseline found for partial singleton update at {}", consensusTimestamp);
            return null;
        }

        return ClprEndpointManifest.builder()
                .consensusTimestamp(consensusTimestamp)
                .endpoints(
                        CLPR_ENDPOINT_MANIFEST_ENDPOINTS.isPresent(update, value)
                                ? ClprStateChanges.toEndpoints(value.getEndpointsList())
                                : baseline.getEndpoints())
                .serviceAddress(
                        CLPR_ENDPOINT_MANIFEST_SERVICE_ADDRESS.isPresent(update, value)
                                ? DomainUtils.toBytes(value.getServiceAddress())
                                : baseline.getServiceAddress())
                .version(
                        CLPR_ENDPOINT_MANIFEST_VERSION.isPresent(update, value)
                                ? value.getVersion()
                                : baseline.getVersion())
                .build();
    }

    /**
     * Builds the full {@link ClprLedgerConfiguration} row for a singleton state change. Same merge rule as
     * {@link #toEndpointManifest}.
     */
    private @Nullable ClprLedgerConfiguration toLedgerConfiguration(
            SingletonUpdateChange update, long consensusTimestamp) {
        final var value = update.getClprLedgerConfigurationValue();
        if (!update.getPartial()) {
            if (!value.hasTimestamp()) {
                Utility.handleRecoverableError(
                        "Missing CLPR ledger configuration timestamp in full singleton update at {}",
                        consensusTimestamp);
                return null;
            }
            return ClprLedgerConfiguration.builder()
                    .chainId(value.getChainId())
                    .configurationTimestamp(DomainUtils.timestampInNanosMax(value.getTimestamp()))
                    .consensusTimestamp(consensusTimestamp)
                    .initialTrustAnchor(DomainUtils.toBytes(value.getInitialTrustAnchor()))
                    .initialTrustAnchorId(DomainUtils.toBytes(value.getInitialTrustAnchorId()))
                    .protocolVersion(Integer.toUnsignedLong(value.getProtocolVersion()))
                    .serviceAddress(DomainUtils.toBytes(value.getServiceAddress()))
                    .throttle(ClprThrottleConverter.from(value))
                    .build();
        }

        final var baseline = clprLedgerConfigurationService.lookup();
        if (baseline == null) {
            Utility.handleRecoverableError(
                    "No clpr_ledger_configuration baseline found for partial singleton update at {}",
                    consensusTimestamp);
            return null;
        }

        final var clearsTimestamp =
                update.getClearedFieldsList().contains(CLPR_LEDGER_CONFIGURATION_TIMESTAMP.fieldNumber());
        if (clearsTimestamp) {
            Utility.handleRecoverableError(
                    "CLPR ledger configuration state change unexpectedly clears configuration timestamp at {}",
                    consensusTimestamp);
        }

        return ClprLedgerConfiguration.builder()
                .chainId(
                        CLPR_LEDGER_CONFIGURATION_CHAIN_ID.isPresent(update, value)
                                ? value.getChainId()
                                : baseline.getChainId())
                .configurationTimestamp(
                        !clearsTimestamp && value.hasTimestamp()
                                ? DomainUtils.timestampInNanosMax(value.getTimestamp())
                                : baseline.getConfigurationTimestamp())
                .consensusTimestamp(consensusTimestamp)
                .initialTrustAnchor(
                        CLPR_LEDGER_CONFIGURATION_INITIAL_TRUST_ANCHOR.isPresent(update, value)
                                ? DomainUtils.toBytes(value.getInitialTrustAnchor())
                                : baseline.getInitialTrustAnchor())
                .initialTrustAnchorId(
                        CLPR_LEDGER_CONFIGURATION_INITIAL_TRUST_ANCHOR_ID.isPresent(update, value)
                                ? DomainUtils.toBytes(value.getInitialTrustAnchorId())
                                : baseline.getInitialTrustAnchorId())
                .protocolVersion(
                        CLPR_LEDGER_CONFIGURATION_PROTOCOL_VERSION.isPresent(update, value)
                                ? Integer.toUnsignedLong(value.getProtocolVersion())
                                : baseline.getProtocolVersion())
                .serviceAddress(
                        CLPR_LEDGER_CONFIGURATION_SERVICE_ADDRESS.isPresent(update, value)
                                ? DomainUtils.toBytes(value.getServiceAddress())
                                : baseline.getServiceAddress())
                .throttle(
                        CLPR_LEDGER_CONFIGURATION_THROTTLES.isPresent(update, value)
                                ? ClprThrottleConverter.from(value)
                                : baseline.getThrottle())
                .build();
    }

    private @Nullable ClprMessage toMessage(ClprMessageEntry entry, long consensusTimestamp) {
        final var key = entry.key();
        final var value = entry.value();
        final var payload = value.getPayload();
        final var messageBuilder = ClprMessage.builder()
                .channelId(DomainUtils.toBytes(key.getChannelId()))
                .messageId(key.getMessageId())
                .consensusTimestamp(consensusTimestamp)
                .runningHash(DomainUtils.toBytes(value.getRunningHashAfterProcessing()));

        switch (payload.getPayloadCase()) {
            case MESSAGE -> {
                final var message = payload.getMessage();
                messageBuilder
                        .messageType(MESSAGE_FIELD_NUMBER)
                        .connectorId(DomainUtils.toBytes(message.getConnectorId()))
                        .sender(DomainUtils.toBytes(message.getSender()))
                        .targetApplication(DomainUtils.toBytes(message.getTargetApplication()))
                        .messageData(DomainUtils.toBytes(message.getMessageData()));
            }
            case MESSAGE_REPLY -> {
                // connector_id stays null: ClprMessageReply has no connector_id field on the wire
                final var reply = payload.getMessageReply();
                messageBuilder
                        .messageType(MESSAGE_REPLY_FIELD_NUMBER)
                        .replyToMessageId(reply.getMessageId())
                        .replyStatus(Utility.toSmallint("ClprMessageReply status", reply.getStatusValue()))
                        .messageData(DomainUtils.toBytes(reply.getMessageReplyData()));
            }
            // The row keeps its identity and running hash even when the control payload can't be decoded
            case CONTROL ->
                messageBuilder
                        .messageType(CONTROL_FIELD_NUMBER)
                        .controlMessage(toControlMessage(payload.getControl(), consensusTimestamp));
            default -> {
                final var messageType = toUnknownMessageType(payload, consensusTimestamp);
                if (messageType == null) {
                    return null;
                }
                messageBuilder.messageType(messageType);
            }
        }

        return messageBuilder.build();
    }

    private ClprConnector toRemovedConnector(ClprConnectorKey key, long consensusTimestamp) {
        return ClprConnector.builder()
                .channelId(DomainUtils.toBytes(key.getChannelId()))
                .connectorId(DomainUtils.toBytes(key.getConnectorId()))
                .status(ClprConnectorStatus.DELETED)
                .timestampRange(Range.atLeast(consensusTimestamp))
                .build();
    }

    /**
     * payload.getPayloadCase() returns PAYLOAD_NOT_SET both for a genuinely empty payload and for a future payload
     * variant this mirror node doesn't know about yet -- the two are told apart by checking for an unknown field,
     * same fallback as RecordItem.parseTransactionType().
     */
    private static @Nullable Integer toUnknownMessageType(ClprMessagePayload payload, long consensusTimestamp) {
        final var unknownFields = payload.getUnknownFields().asMap().keySet();
        if (unknownFields.size() != 1) {
            Utility.handleRecoverableError(
                    "Unexpected CLPR message payload case {} at {}", payload.getPayloadCase(), consensusTimestamp);
            return null;
        }

        final var messageType = unknownFields.iterator().next();
        if (!DomainUtils.isSmallint(messageType)) {
            Utility.handleRecoverableError(
                    "Encountered out-of-range CLPR message type {} at {}", messageType, consensusTimestamp);
            return null;
        }

        Utility.handleRecoverableError(
                "Encountered unknown CLPR message type {} at {}", messageType, consensusTimestamp);
        return messageType;
    }
}

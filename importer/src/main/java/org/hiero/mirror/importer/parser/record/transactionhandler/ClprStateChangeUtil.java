// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PENDING_VALUE;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ACKED_MESSAGE_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_CHANNEL_CONTEXT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST_PROOF_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_ENDPOINT_MANIFEST_VERSION;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_LAST_CONFIG_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_NEXT_MESSAGE_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_CONFIG_TIMESTAMP;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_MANIFEST_RECOVERED;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_PEER_THROTTLES;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_RECEIVED_MESSAGE_ID;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_RECEIVED_RUNNING_HASH;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_SALT;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_SENT_RUNNING_HASH;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_STATUS;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_TRUST_ANCHOR;
import static org.hiero.mirror.common.domain.transaction.StateFields.CLPR_CHANNEL_TRUST_ANCHOR_ID;
import static org.hiero.mirror.importer.util.Utility.clampUint64;

import com.hederahashgraph.api.proto.java.ClprEndpointManifest;
import java.util.ArrayList;
import java.util.List;
import lombok.experimental.UtilityClass;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprServiceEndpoint;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.importer.util.Utility;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
@UtilityClass
final class ClprStateChangeUtil {

    /**
     * Reports a recoverable error when a successful transaction is missing a required state change.
     */
    static boolean isMissingStateChange(
            @Nullable Object value, String description, String transactionName, long consensusTimestamp) {
        if (value != null) {
            return false;
        }

        Utility.handleRecoverableError(
                "No {} state change found for successful {} at {}", description, transactionName, consensusTimestamp);
        return true;
    }

    /**
     * Maps an unresolved id to {@link EntityId#ZERO}. Not null columns need it, and {@code EntityIdConverter}
     * compares by reference so {@link EntityId#EMPTY}, though equal, would persist as NULL.
     */
    static EntityId orZero(EntityId entityId) {
        return EntityId.isEmpty(entityId) ? EntityId.ZERO : entityId;
    }

    /**
     * Populates every field present in {@code entry}'s state change. A full update has every field present; a
     * partial update only has the top-level fields that changed or were explicitly cleared -- any field absent from
     * a partial update is left unset on the builder so the upsert/merge layer carries the existing value forward.
     */
    static ClprChannel.ClprChannelBuilder<?, ?> populateFromStateChange(ClprChannelEntry entry) {
        final var mapUpdate = entry.mapUpdate();
        final var value = entry.value();
        // These nullable fields are not expected to be cleared by consensus. The merge/upsert layer treats
        // null as an omitted update, so report an unexpected clear rather than silently preserving the old value.
        if (mapUpdate.getPartial()) {
            final var clearedFields = mapUpdate.getClearedFieldsList();
            if (clearedFields.contains(CLPR_CHANNEL_ENDPOINT_MANIFEST_PROOF_TIMESTAMP.fieldNumber())
                    || clearedFields.contains(CLPR_CHANNEL_LAST_CONFIG_TIMESTAMP.fieldNumber())
                    || clearedFields.contains(CLPR_CHANNEL_PEER_CONFIG_TIMESTAMP.fieldNumber())
                    || clearedFields.contains(CLPR_CHANNEL_PEER_MANIFEST_RECOVERED.fieldNumber())
                    || clearedFields.contains(CLPR_CHANNEL_PEER_THROTTLES.fieldNumber())) {
                Utility.handleRecoverableError(
                        "ClprChannel state change unexpectedly clears nullable fields: {}", clearedFields);
            }
        }

        final var builder = ClprChannel.builder().channelId(DomainUtils.toBytes(entry.channelId()));

        if (CLPR_CHANNEL_STATUS.isPresent(mapUpdate, value)) {
            builder.status(toChannelStatus(value.getStatusValue()));
        }
        if (CLPR_CHANNEL_NEXT_MESSAGE_ID.isPresent(mapUpdate, value)) {
            builder.nextMessageId(value.getNextMessageId());
        }
        if (CLPR_CHANNEL_ACKED_MESSAGE_ID.isPresent(mapUpdate, value)) {
            builder.ackedMessageId(value.getAckedMessageId());
        }
        if (CLPR_CHANNEL_SENT_RUNNING_HASH.isPresent(mapUpdate, value)) {
            builder.sentRunningHash(DomainUtils.toBytes(value.getSentRunningHash()));
        }
        if (CLPR_CHANNEL_RECEIVED_MESSAGE_ID.isPresent(mapUpdate, value)) {
            builder.receivedMessageId(value.getReceivedMessageId());
        }
        if (CLPR_CHANNEL_RECEIVED_RUNNING_HASH.isPresent(mapUpdate, value)) {
            builder.receivedRunningHash(DomainUtils.toBytes(value.getReceivedRunningHash()));
        }
        if (CLPR_CHANNEL_SALT.isPresent(mapUpdate, value)) {
            builder.salt(DomainUtils.toBytes(value.getSalt()));
        }
        if (CLPR_CHANNEL_TRUST_ANCHOR.isPresent(mapUpdate, value)) {
            builder.trustAnchor(DomainUtils.toBytes(value.getTrustAnchor()));
        }
        if (CLPR_CHANNEL_TRUST_ANCHOR_ID.isPresent(mapUpdate, value)) {
            builder.trustAnchorId(DomainUtils.toBytes(value.getTrustAnchorId()));
        }
        if (CLPR_CHANNEL_CHANNEL_CONTEXT.isPresent(mapUpdate, value)) {
            builder.channelContext(DomainUtils.toBytes(value.getChannelContext()));
        }
        if (CLPR_CHANNEL_ENDPOINT_MANIFEST_PROOF_TIMESTAMP.isPresent(mapUpdate, value)) {
            final var proofTimestamp = value.hasEndpointManifestProofTimestamp()
                    ? DomainUtils.timestampInNanosMax(value.getEndpointManifestProofTimestamp())
                    : null;
            builder.endpointManifestProofTimestamp(proofTimestamp);
        }
        if (CLPR_CHANNEL_ENDPOINT_MANIFEST_VERSION.isPresent(mapUpdate, value)) {
            builder.endpointManifestVersion(
                    clampUint64("ClprChannel endpoint_manifest_version", value.getEndpointManifestVersion()));
        }
        if (CLPR_CHANNEL_LAST_CONFIG_TIMESTAMP.isPresent(mapUpdate, value)) {
            builder.lastConfigTimestamp(
                    value.hasLastConfigTimestamp()
                            ? DomainUtils.timestampInNanosMax(value.getLastConfigTimestamp())
                            : null);
        }
        if (CLPR_CHANNEL_PEER_CONFIG_TIMESTAMP.isPresent(mapUpdate, value)) {
            builder.peerConfigTimestamp(
                    value.hasPeerConfigTimestamp()
                            ? DomainUtils.timestampInNanosMax(value.getPeerConfigTimestamp())
                            : null);
        }
        if (CLPR_CHANNEL_PEER_MANIFEST_RECOVERED.isPresent(mapUpdate, value)) {
            builder.peerManifestRecovered(value.getPeerManifestRecovered());
        }
        if (CLPR_CHANNEL_PEER_THROTTLES.isPresent(mapUpdate, value)) {
            builder.peerThrottle(
                    value.hasPeerThrottles() ? ClprThrottleConverter.from(value.getPeerThrottles()) : null);
        }
        if (CLPR_CHANNEL_ENDPOINT_MANIFEST.isPresent(mapUpdate, value)) {
            builder.endpointManifest(
                    value.hasEndpointManifest() ? toEndpoints(value.getEndpointManifest()) : List.of());
        }

        return builder;
    }

    static List<ClprEndpoint> toEndpoints(ClprEndpointManifest manifest) {
        final var endpoints = manifest.getEndpointsList();
        final var result = new ArrayList<ClprEndpoint>(endpoints.size());
        for (final var endpoint : endpoints) {
            if (!endpoint.hasServiceEndpoint()) {
                DomainUtils.logRecoverableError("Skipping ClprEndpoint without a service endpoint");
                continue;
            }

            final var serviceEndpoint = endpoint.getServiceEndpoint();
            result.add(ClprEndpoint.builder()
                    .serviceEndpoint(new ClprServiceEndpoint(serviceEndpoint.getIpAddress(), serviceEndpoint.getPort()))
                    .tlsCertificate(DomainUtils.toBytes(endpoint.getTlsCertificate()))
                    .accountId(DomainUtils.toBytes(endpoint.getAccountId()))
                    .build());
        }
        return result;
    }

    private static int toChannelStatus(int status) {
        if (status == PENDING_VALUE) {
            // ClprCreateChannel creates a channel directly in ACTIVE status; PENDING is unexpected in local
            // channel state but remains a valid protobuf enum value.
            Utility.handleRecoverableError("ClprChannel state change unexpectedly reverted to PENDING status");
        }

        return Utility.toSmallint("ClprChannel status", status);
    }
}

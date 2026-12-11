// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.valueOf;

import jakarta.inject.Named;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration;
import org.hiero.mirror.restjava.common.RangeOperator;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprConnectorsRequest;
import org.hiero.mirror.restjava.exception.EntityNotFoundException;
import org.hiero.mirror.restjava.repository.ClprChannelRepository;
import org.hiero.mirror.restjava.repository.ClprConnectorRepository;
import org.hiero.mirror.restjava.repository.ClprEndpointManifestRepository;
import org.hiero.mirror.restjava.repository.ClprLedgerConfigurationRepository;

@Named
@RequiredArgsConstructor
final class ClprServiceImpl implements ClprService {

    private final ClprChannelRepository channelRepository;
    private final ClprConnectorRepository connectorRepository;
    private final ClprEndpointManifestRepository endpointManifestRepository;
    private final ClprLedgerConfigurationRepository ledgerConfigurationRepository;

    @Override
    public List<ClprChannel> getChannels(ClprChannelsRequest request) {
        final var channelId = request.getChannelId();
        final var status = request.getStatus();
        final var bounds = getBounds(request.getTimestamp());
        final Integer statusNumber = status != null ? valueOf(status.name()).getNumber() : null;

        // Without a timestamp the bounds are open, so this is the channel's current state
        if (channelId != null) {
            return channelRepository.findByChannelIdAndTimestampBetween(
                    channelId, bounds.lower(), bounds.upper(), statusNumber);
        }

        return channelRepository.findAllByCreatedTimestampBetween(
                bounds.lower(), bounds.upper(), statusNumber, request.getOrder(), request.getLimit());
    }

    @Override
    public List<ClprConnector> getConnectors(ClprConnectorsRequest request) {
        final var channelId = request.getChannelId().bytes();
        final var connectorId = request.getConnectorId();
        final var bounds = getBounds(request.getTimestamp());

        // Without a timestamp the bounds are open, so this is the connector's current state
        if (connectorId != null) {
            return connectorRepository.findByChannelIdAndConnectorIdAndTimestampBetween(
                    channelId, connectorId.bytes(), bounds.lower(), bounds.upper());
        }

        return connectorRepository.findAllByChannelIdAndCreatedTimestampBetween(
                channelId, bounds.lower(), bounds.upper(), request.getOrder(), request.getLimit());
    }

    @Override
    public ClprEndpointManifest getEndpointManifest(Bound timestamp) {
        final var bounds = getBounds(timestamp);
        final var manifest =
                endpointManifestRepository.findFirstByConsensusTimestampBetweenOrderByConsensusTimestampDesc(
                        bounds.lower(), bounds.upper());
        if (manifest == null) {
            throw new EntityNotFoundException("CLPR endpoint manifest not found");
        }

        return manifest;
    }

    @Override
    public ClprLedgerConfiguration getLedgerConfiguration(Bound timestamp) {
        final var bounds = getBounds(timestamp);
        final var configuration =
                ledgerConfigurationRepository.findFirstByConsensusTimestampBetweenOrderByConsensusTimestampDesc(
                        bounds.lower(), bounds.upper());
        if (configuration == null) {
            throw new EntityNotFoundException("CLPR ledger configuration not found");
        }

        return configuration;
    }

    /** Validates the timestamp and returns its inclusive bounds. */
    private TimestampBounds getBounds(Bound timestamp) {
        timestamp.verifyUnsupported(RangeOperator.NE);
        timestamp.verifySingleOccurrence();

        final long lowerBound = timestamp.getAdjustedLowerRangeValue();
        final long upperBound = timestamp.adjustUpperBound();
        if (lowerBound > upperBound) {
            throw new IllegalArgumentException("Invalid range provided for timestamp");
        }

        return new TimestampBounds(lowerBound, upperBound);
    }

    private record TimestampBounds(long lower, long upper) {}
}

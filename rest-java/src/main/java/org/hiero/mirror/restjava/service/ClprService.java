// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.common.domain.clpr.ClprConnector;
import org.hiero.mirror.common.domain.clpr.ClprEndpointManifest;
import org.hiero.mirror.common.domain.clpr.ClprLedgerConfiguration;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprConnectorsRequest;

public interface ClprService {

    /**
     * Returns channels. With a {@code channelId} and no timestamp, that channel's current state; with a
     * {@code channelId} and a timestamp, its state as of that timestamp; without a {@code channelId}, the channels
     * whose creation timestamp is within the timestamp bounds, ordered by creation timestamp. A status filters the
     * result.
     */
    List<ClprChannel> getChannels(ClprChannelsRequest request);

    /**
     * Returns the channel's connectors. With a {@code connectorId} and no timestamp, that connector's current state;
     * with a {@code connectorId} and a timestamp, its state as of that timestamp; without a {@code connectorId}, the
     * connectors whose creation timestamp is within the timestamp bounds, ordered by creation timestamp.
     */
    List<ClprConnector> getConnectors(ClprConnectorsRequest request);

    /**
     * Returns the latest endpoint manifest within the timestamp bounds.
     *
     * @throws org.hiero.mirror.restjava.exception.EntityNotFoundException if there is none
     */
    ClprEndpointManifest getEndpointManifest(Bound timestamp);

    /**
     * Returns the latest ledger configuration within the timestamp bounds.
     *
     * @throws org.hiero.mirror.restjava.exception.EntityNotFoundException if there is none
     */
    ClprLedgerConfiguration getLedgerConfiguration(Bound timestamp);
}

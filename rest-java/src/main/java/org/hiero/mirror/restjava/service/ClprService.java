// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;

public interface ClprService {

    /**
     * Returns channels. With a {@code channelId} and no timestamp, that channel's current state; with a
     * {@code channelId} and a timestamp, its state as of that timestamp; without a {@code channelId}, the channels
     * whose creation timestamp is within the timestamp bounds, ordered by creation timestamp. A status filters the
     * result.
     */
    List<ClprChannel> getChannels(ClprChannelsRequest request);
}

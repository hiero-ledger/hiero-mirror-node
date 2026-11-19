// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.service;

import java.util.List;
import org.hiero.mirror.common.domain.clpr.ClprChannel;
import org.hiero.mirror.restjava.dto.ClprChannelsRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesRequest;
import org.hiero.mirror.restjava.dto.ClprMessagesResult;

public interface ClprService {

    /**
     * Returns channels. With a {@code channelId} and no timestamp, that channel's current state; with a
     * {@code channelId} and a timestamp, its state as of that timestamp; without a {@code channelId}, the channels
     * whose creation timestamp is within the timestamp bounds, ordered by creation timestamp. A status filters the
     * result.
     */
    List<ClprChannel> getChannels(ClprChannelsRequest request);

    /**
     * Returns the channel's messages, ordered by consensus timestamp. The timestamp range is bounded, since messages are
     * partitioned by it: an open side defaults to the channel's creation or now, and a range wider than the maximum is
     * truncated to its newest part when descending or its oldest part when ascending. The result says where to continue
     * from when it was truncated. With a {@code connectorId}, only the messages dispatched for that connector, which are
     * the Data messages, are returned.
     */
    ClprMessagesResult getMessages(ClprMessagesRequest request);
}

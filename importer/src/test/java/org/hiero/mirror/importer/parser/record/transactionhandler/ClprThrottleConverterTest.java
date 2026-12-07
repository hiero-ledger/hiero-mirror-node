// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static org.assertj.core.api.Assertions.assertThat;

import com.hederahashgraph.api.proto.java.ClprLedgerConfiguration;
import com.hederahashgraph.api.proto.java.ClprThrottles;
import org.hiero.mirror.common.domain.clpr.ClprThrottle;
import org.junit.jupiter.api.Test;

final class ClprThrottleConverterTest {

    @Test
    void fromThrottlesWidensUint32Fields() {
        // given -- -1 is uint32 max; a plain (long) cast would sign-extend it to -1 instead of 4294967295
        final var throttles = ClprThrottles.newBuilder()
                .setMaxLocalEndpoints(-1)
                .setMaxMessagePayloadBytes(-1)
                .setMaxMessagesPerBundle(-1)
                .setMaxPeerEndpoints(-1)
                .setMaxQueueDepth(-1)
                .build();

        // when
        final var throttle = ClprThrottleConverter.from(throttles);

        // then
        assertThat(throttle)
                .returns(4_294_967_295L, ClprThrottle::getMaxLocalEndpoints)
                .returns(4_294_967_295L, ClprThrottle::getMaxMessagePayloadBytes)
                .returns(4_294_967_295L, ClprThrottle::getMaxMessagesPerBundle)
                .returns(4_294_967_295L, ClprThrottle::getMaxPeerEndpoints)
                .returns(4_294_967_295L, ClprThrottle::getMaxQueueDepth);
    }

    @Test
    void fromThrottlesClampsUint64AboveSignedRange() {
        // given -- -1 is uint64 max, which would store as a negative bigint
        final var throttles = ClprThrottles.newBuilder()
                .setMaxGasPerMessage(-1L)
                .setMaxSyncBytes(Long.MIN_VALUE)
                .build();

        // when
        final var throttle = ClprThrottleConverter.from(throttles);

        // then
        assertThat(throttle)
                .returns(Long.MAX_VALUE, ClprThrottle::getMaxGasPerMessage)
                .returns(Long.MAX_VALUE, ClprThrottle::getMaxSyncBytes);
    }

    @Test
    void fromLedgerConfigurationWithoutThrottlesReturnsNull() {
        assertThat(ClprThrottleConverter.from(ClprLedgerConfiguration.getDefaultInstance()))
                .isNull();
    }
}

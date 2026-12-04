// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.transactionhandler;

import static com.hederahashgraph.api.proto.java.ClprChannelStatus.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.common.domain.transaction.StateChangeTestUtils.clprChannelMapUpdate;

import com.hederahashgraph.api.proto.java.ClprChannel;
import com.hederahashgraph.api.proto.java.ClprEndpoint;
import com.hederahashgraph.api.proto.java.ClprEndpointManifest;
import com.hederahashgraph.api.proto.java.ClprServiceEndpoint;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.transaction.StateChangeContext.ClprChannelEntry;
import org.hiero.mirror.common.util.DomainUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

final class ClprStateChangeUtilTest {

    @Test
    void isMissingStateChange() {
        assertThat(ClprStateChangeUtil.isMissingStateChange(new Object(), "clpr_channel_value", "Test", 1L))
                .isFalse();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void isMissingStateChangeWhenNull(CapturedOutput output) {
        assertThat(ClprStateChangeUtil.isMissingStateChange(null, "clpr_channel_value", "Test", 1L))
                .isTrue();
        assertThat(output.getAll()).contains("No clpr_channel_value state change found for successful Test at 1");
    }

    @Test
    void orZero() {
        final var entityId = EntityId.of(0, 0, 100);

        // ZERO and EMPTY are equal but persist differently, so identity matters
        assertThat(ClprStateChangeUtil.orZero(EntityId.EMPTY)).isSameAs(EntityId.ZERO);
        assertThat(ClprStateChangeUtil.orZero(entityId)).isSameAs(entityId);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void populateFromStateChangePendingStatus(CapturedOutput output) {
        final var value = ClprChannel.newBuilder()
                .setChannelId(DomainUtils.fromBytes(new byte[] {1, 2, 3}))
                .setStatus(PENDING)
                .build();
        final var entry = new ClprChannelEntry(value.getChannelId(), clprChannelMapUpdate(value));

        final var channel = ClprStateChangeUtil.populateFromStateChange(entry).build();

        assertThat(channel.getStatus()).isEqualTo(PENDING.getNumber());
        assertThat(output.getAll()).contains("ClprChannel state change unexpectedly reverted to PENDING status");
    }

    @Test
    void toEndpoints() {
        final var manifest = ClprEndpointManifest.newBuilder()
                .addEndpoints(ClprEndpoint.newBuilder()
                        .setAccountId(DomainUtils.fromBytes(new byte[] {1}))
                        .setServiceEndpoint(ClprServiceEndpoint.newBuilder()
                                .setIpAddress("10.0.0.1")
                                .setPort(50211))
                        .setTlsCertificate(DomainUtils.fromBytes(new byte[] {2})))
                .addEndpoints(ClprEndpoint.getDefaultInstance())
                .build();

        assertThat(ClprStateChangeUtil.toEndpoints(manifest))
                .satisfiesExactly(
                        first -> {
                            assertThat(first.getAccountId()).containsExactly(1);
                            assertThat(first.getServiceEndpoint())
                                    .isEqualTo(new org.hiero.mirror.common.domain.clpr.ClprServiceEndpoint(
                                            "10.0.0.1", 50211));
                            assertThat(first.getTlsCertificate()).containsExactly(2);
                        },
                        // An endpoint without a service endpoint maps to an empty address and port 0
                        second -> assertThat(second.getServiceEndpoint())
                                .isEqualTo(new org.hiero.mirror.common.domain.clpr.ClprServiceEndpoint("", 0)));
    }

    @Test
    void toEndpointsEmpty() {
        assertThat(ClprStateChangeUtil.toEndpoints(ClprEndpointManifest.getDefaultInstance()))
                .isEmpty();
    }
}

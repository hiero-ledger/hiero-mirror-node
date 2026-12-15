// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import jakarta.inject.Named;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import lombok.CustomLog;
import org.hiero.mirror.monitor.subscribe.rest.RestApiClient;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Compares the newest block on this cluster with the newest block on the healthy peer cluster, polling in the background
 * so health requests never wait on the network.
 */
@CustomLog
@Named
@NullMarked
final class ImporterLagHealthIndicator implements HealthIndicator {

    private static final Health UP = Health.up().build();

    private volatile Health health = Health.unknown().build();
    private final PeerClient peer;
    private final ImporterLagHealthProperties properties;
    private final RestApiClient restApiClient;

    ImporterLagHealthIndicator(
            final ImporterLagHealthProperties properties,
            final RestApiClient restApiClient,
            final WebClient.Builder webClientBuilder) {
        this.properties = properties;
        this.restApiClient = restApiClient;
        this.peer = new PeerClient(properties.getPeerBaseUrl(), webClientBuilder, properties.getTimeout());
    }

    @Override
    public Health health() {
        return properties.isEnabled() ? health : UP;
    }

    /**
     * Reports down when the local tip is missing or more than the threshold behind the peer tip, and unknown when
     * there's no peer tip to compare against. Tips are never compared with the wall clock, so clusters lagging together
     * stay up.
     */
    static Health evaluate(
            final @Nullable Instant localTip, final @Nullable Instant peerTip, final Duration threshold) {
        if (peerTip == null) {
            return toHealth(Status.UNKNOWN, "Peer is unhealthy or unreachable", localTip, null);
        }

        if (localTip == null) {
            return toHealth(Status.DOWN, "Local tip is unavailable", null, peerTip);
        }

        return Duration.between(localTip, peerTip).compareTo(threshold) > 0
                ? toHealth(Status.DOWN, "Local tip is behind the peer", localTip, peerTip)
                : toHealth(Status.UP, "Local tip is within the threshold of the peer", localTip, peerTip);
    }

    @Scheduled(fixedDelayString = "${hiero.mirror.monitor.health.importer-lag.interval:10s}")
    void poll() {
        if (!properties.isEnabled()) {
            return;
        }

        try {
            final var threshold = properties.getThreshold();
            final var current = Mono.zip(
                            getLocalTip(),
                            getPeerTip(),
                            (localTip, peerTip) -> evaluate(localTip.orElse(null), peerTip.orElse(null), threshold))
                    .block(properties.getTimeout().multipliedBy(2));
            update(Objects.requireNonNull(current, "No poll result"));
        } catch (final RuntimeException e) {
            update(toHealth(Status.UNKNOWN, "Lag check failed: " + e.getMessage(), null, null));
        }
    }

    private Mono<Optional<Instant>> getLocalTip() {
        return restApiClient
                .getLatestBlock()
                .mapNotNull(PeerClient::parseTip)
                .timeout(properties.getTimeout())
                .doOnError(e -> log.debug("Unable to get the local tip: {}", e.getMessage()))
                .onErrorComplete()
                .singleOptional();
    }

    // The peer tip only counts when the peer's own health group is up
    private Mono<Optional<Instant>> getPeerTip() {
        return Mono.zip(peer.isUp(), peer.getTip().singleOptional(), (up, tip) -> up ? tip : Optional.empty());
    }

    private static Health toHealth(
            final Status status,
            final String reason,
            final @Nullable Instant localTip,
            final @Nullable Instant peerTip) {
        final var builder = Health.status(status).withDetail("reason", reason);
        if (localTip != null && peerTip != null) {
            // Seconds with millisecond precision, negative when the local tip is ahead of the peer
            final var behind = Duration.between(localTip, peerTip).toMillis();
            builder.withDetail("behind", BigDecimal.valueOf(behind, 3).toPlainString() + "s");
        }
        if (localTip != null) {
            builder.withDetail("localTip", localTip.toString());
        }
        if (peerTip != null) {
            builder.withDetail("peerTip", peerTip.toString());
        }
        return builder.build();
    }

    // Logs every down result, and an up or unknown result only when the status changes
    private void update(final Health current) {
        final var previous = health.getStatus();
        health = current;

        final var status = current.getStatus();
        if (Status.DOWN.equals(status)) {
            log.warn("Importer lag status is DOWN {}", current.getDetails());
            return;
        }

        if (status.equals(previous)) {
            return;
        }

        log.info("Importer lag status changed from {} to {} {}", previous, status, current.getDetails());
    }
}

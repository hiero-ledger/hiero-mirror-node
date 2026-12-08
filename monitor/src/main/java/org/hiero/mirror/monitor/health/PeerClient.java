// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.CustomLog;
import org.hiero.mirror.rest.model.BlocksResponse;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Reads a peer cluster's latest block and the health of its peer health group. Failures and timeouts resolve to an
 * empty tip or a peer that isn't up, never to an error.
 */
@CustomLog
@NullMarked
final class PeerClient {

    static final String HEALTH_PATH = "/actuator/health/peer";
    static final String LATEST_BLOCK_PATH = "/api/v1/blocks?limit=1&order=desc";

    private final Duration timeout;
    private final WebClient webClient;

    PeerClient(final String baseUrl, final WebClient.Builder builder, final Duration timeout) {
        this.timeout = timeout;
        this.webClient = builder.clone()
                .baseUrl(baseUrl)
                .defaultHeaders(h -> h.setAccept(List.of(MediaType.APPLICATION_JSON)))
                .build();
    }

    Mono<Instant> getTip() {
        return webClient
                .get()
                .uri(LATEST_BLOCK_PATH)
                .retrieve()
                .bodyToMono(BlocksResponse.class)
                .mapNotNull(PeerClient::parseTip)
                .timeout(timeout)
                .doOnError(e -> log.debug("Unable to get the peer tip: {}", e.getMessage()))
                .onErrorComplete();
    }

    /**
     * Returns whether the peer health group responds with HTTP 200, whatever status the body reports. This mirrors the
     * load balancer health check, which only treats a 200 as healthy, so an UNKNOWN peer that still receives traffic
     * counts as up.
     */
    Mono<Boolean> isUp() {
        return webClient
                .get()
                .uri(HEALTH_PATH)
                .exchangeToMono(response ->
                        response.releaseBody().thenReturn(response.statusCode().value() == HttpStatus.OK.value()))
                .timeout(timeout)
                .doOnError(e -> log.debug("Unable to get the peer health: {}", e.getMessage()))
                .onErrorReturn(false)
                .defaultIfEmpty(false);
    }

    /**
     * Returns the consensus end of the newest block in a blocks response, or null if there is none.
     */
    static @Nullable Instant parseTip(final BlocksResponse response) {
        final var blocks = response.getBlocks();
        if (blocks == null || blocks.isEmpty()) {
            return null;
        }

        final var timestamp = blocks.getFirst().getTimestamp();
        final var to = timestamp != null ? timestamp.getTo() : null;
        if (to == null) {
            return null;
        }

        final var seconds = new BigDecimal(to);
        final long nanos = seconds.remainder(BigDecimal.ONE).movePointRight(9).longValue();
        return Instant.ofEpochSecond(seconds.longValue(), nanos);
    }
}

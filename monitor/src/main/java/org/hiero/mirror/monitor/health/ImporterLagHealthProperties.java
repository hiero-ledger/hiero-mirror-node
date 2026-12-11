// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import lombok.Data;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
@ConfigurationProperties(prefix = "hiero.mirror.monitor.health.importer-lag")
final class ImporterLagHealthProperties {

    /**
     * Enable the lag indicator. It only runs when a peer base URL is configured.
     */
    private boolean enabled = true;

    /**
     * How long to wait between polls of the local and peer clusters.
     */
    @DurationMin(seconds = 5)
    @NotNull
    private Duration interval = Duration.ofSeconds(10);

    /**
     * Base URL that routes to the peer cluster's REST API and monitor.
     */
    @NotNull
    private String peerBaseUrl = "";

    /**
     * How far the peer's tip can be ahead of the local tip before this cluster is down.
     */
    @DurationMin(seconds = 10)
    @NotNull
    private Duration threshold = Duration.ofSeconds(20);

    /**
     * Timeout for each HTTP request.
     */
    @DurationMin(seconds = 1)
    @NotNull
    private Duration timeout = Duration.ofSeconds(3);

    boolean isEnabled() {
        return enabled && !peerBaseUrl.isBlank();
    }
}

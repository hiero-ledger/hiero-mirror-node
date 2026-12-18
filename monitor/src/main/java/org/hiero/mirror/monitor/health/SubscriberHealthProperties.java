// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import lombok.Data;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
@ConfigurationProperties("hiero.mirror.monitor.health.subscriber")
public class SubscriberHealthProperties {

    /**
     * How long health probes reuse the last result, so a burst of probes sends one round of REST requests. Zero
     * disables caching.
     */
    @DurationMin(millis = 0)
    @NotNull
    private Duration cacheExpiry = Duration.ofSeconds(5);

    /**
     * Whether the subscriber health indicator contributes to cluster health. When disabled, the indicator
     * reports UP and does not check publish or subscribe rates.
     */
    private boolean enabled = true;

    /**
     * Number of consecutive non-DOWN results required to clear a DOWN status. Defaults to the GCE load
     * balancer's unhealthyThreshold so a real outage reliably produces enough consecutive DOWN polls to
     * pull the backend out of rotation, instead of one lucky successful poll masking it.
     */
    @Min(1)
    private int recoveryThreshold = 3;
}

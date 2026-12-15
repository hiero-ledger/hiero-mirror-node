// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import lombok.Data;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
public class ApiProperties {

    /**
     * Whether this API endpoint is enabled. Disabled endpoints return HTTP 501.
     */
    private boolean enabled = true;

    @NotNull
    @Valid
    private RequestProperties request = new RequestProperties();

    @NotNull
    @Valid
    private ResponseProperties response = new ResponseProperties();

    @Data
    @Validated
    public static class RequestProperties {

        /**
         * Maximum requests admitted for this endpoint before one must finish. Each permit is held until the response is
         * fully written or the request ends, then restored. A value of zero disables endpoint-specific throttling.
         */
        @Min(0)
        private long throttle;
    }

    @Data
    @Validated
    public static class ResponseProperties {

        /**
         * Response headers to add for this API endpoint. Header names are case-insensitive.
         */
        @NotNull
        private Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        @NotNull
        @DurationMin(seconds = 1L)
        private Duration timeout = Duration.ofSeconds(4L);
    }
}

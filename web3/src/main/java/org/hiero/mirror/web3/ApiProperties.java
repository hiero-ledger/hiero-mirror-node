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
         * Maximum number of this endpoint's responses in flight. When unset, the limit is {@link #throttle}. A value of
         * zero leaves the number of in-flight responses unbounded.
         */
        @Min(0)
        private Integer maxInflight;

        /**
         * Maximum requests per second for this endpoint. A value of zero disables endpoint-specific throttling.
         */
        @Min(0)
        private long throttle;

        /** The in-flight cap: {@link #maxInflight} when set, otherwise {@link #throttle}. */
        public Integer getMaxInflight() {
            if (maxInflight != null) {
                return maxInflight;
            }
            return (int) Math.min(throttle, Integer.MAX_VALUE);
        }
    }

    @Data
    @Validated
    public static class ResponseProperties {

        /**
         * Response headers to add for this API endpoint. Header names are case-insensitive.
         */
        @NotNull
        private Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        /**
         * Per-endpoint response timeout. A response still being written this long after its first byte is aborted and
         * its memory is released. Ignored when the endpoint throttle is zero.
         */
        @NotNull
        @DurationMin(seconds = 1L)
        private Duration timeout = Duration.ofSeconds(4L);
    }
}

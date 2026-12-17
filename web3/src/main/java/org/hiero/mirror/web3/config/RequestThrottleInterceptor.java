// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies each endpoint's requests-per-second limit. A consumed token returns only through the bucket's per-second
 * refill. {@link #afterCompletion} releases an opcode trace's memory reservation.
 */
@Named
@RequiredArgsConstructor
final class RequestThrottleInterceptor implements HandlerInterceptor {

    private static final String REQUEST_PER_SECOND_LIMIT_EXCEEDED = "Requests per second rate limit exceeded";

    private final Map<ApiEndpointName, Bucket> buckets = new ConcurrentHashMap<>();
    private final TraceMemoryBudget traceMemoryBudget;
    private final Web3Properties web3Properties;

    @Override
    public void afterCompletion(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final Object handler,
            final Exception ex) {
        traceMemoryBudget.release(request);
    }

    @Override
    public boolean preHandle(
            final HttpServletRequest request, final HttpServletResponse response, final Object handler) {
        if (!(request.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String requestMapping)) {
            return true;
        }

        final var endpoint = ApiEndpointName.fromPath(requestMapping);
        if (endpoint == null) {
            return true;
        }

        final long rateLimit = web3Properties.getApi(endpoint).getRequest().getThrottle();
        if (rateLimit == 0) {
            return true;
        }

        final var bucket = buckets.computeIfAbsent(endpoint, ignored -> createBucket(rateLimit));
        if (!bucket.tryConsume(1)) {
            throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
        }
        return true;
    }

    private Bucket createBucket(final long rateLimit) {
        final var limit = Bandwidth.builder()
                .capacity(rateLimit)
                .refillGreedy(rateLimit, Duration.ofSeconds(1))
                .build();
        return Bucket.builder().addLimit(limit).build();
    }
}

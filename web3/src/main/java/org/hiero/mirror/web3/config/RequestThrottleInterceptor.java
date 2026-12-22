// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies each endpoint's requests-per-second limit. A consumed token returns only through the bucket's per-second
 * refill. Responses are also limited to that many in flight, independent of how slowly a client reads, and
 * {@link #afterCompletion} releases the in-flight permit and an opcode trace's memory reservation.
 */
@Named
final class RequestThrottleInterceptor implements HandlerInterceptor {

    private static final String IN_FLIGHT_ATTRIBUTE = RequestThrottleInterceptor.class.getName() + ".inFlight";
    private static final String REQUEST_PER_SECOND_LIMIT_EXCEEDED = "Requests per second rate limit exceeded";

    private final Map<ApiEndpointName, EndpointThrottle> throttles = new ConcurrentHashMap<>();
    private final TraceMemoryBudget traceMemoryBudget;
    private final Web3Properties web3Properties;
    private final TimeMeter timeMeter;

    @Inject
    RequestThrottleInterceptor(final TraceMemoryBudget traceMemoryBudget, final Web3Properties web3Properties) {
        this(traceMemoryBudget, web3Properties, TimeMeter.SYSTEM_NANOTIME);
    }

    RequestThrottleInterceptor(
            final TraceMemoryBudget traceMemoryBudget, final Web3Properties web3Properties, final TimeMeter timeMeter) {
        this.traceMemoryBudget = traceMemoryBudget;
        this.web3Properties = web3Properties;
        this.timeMeter = timeMeter;
    }

    @Override
    public void afterCompletion(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final Object handler,
            final Exception ex) {
        traceMemoryBudget.release(request);
        releaseInFlight(request);
    }

    @Override
    public boolean preHandle(
            final HttpServletRequest request, final HttpServletResponse response, final Object handler) {
        request.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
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

        final var throttle = throttles.computeIfAbsent(endpoint, ignored -> new EndpointThrottle(rateLimit, timeMeter));
        if (!acquireInFlight(request, throttle.inFlight(), rateLimit)) {
            throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
        }

        if (!throttle.bucket().tryConsume(1)) {
            releaseInFlight(request);
            throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
        }
        return true;
    }

    private boolean acquireInFlight(final HttpServletRequest request, final AtomicLong counter, final long rateLimit) {
        while (true) {
            final long current = counter.get();
            if (current >= rateLimit) {
                return false;
            }
            if (counter.compareAndSet(current, current + 1)) {
                request.setAttribute(IN_FLIGHT_ATTRIBUTE, counter);
                return true;
            }
        }
    }

    private void releaseInFlight(final HttpServletRequest request) {
        if (request.getAttribute(IN_FLIGHT_ATTRIBUTE) instanceof AtomicLong counter) {
            request.removeAttribute(IN_FLIGHT_ATTRIBUTE);
            counter.decrementAndGet();
        }
    }

    /** The rate bucket and the in-flight counter for one endpoint, created together on the first request. */
    private record EndpointThrottle(Bucket bucket, AtomicLong inFlight) {

        private EndpointThrottle(final long rateLimit, final TimeMeter timeMeter) {
            this(createBucket(rateLimit, timeMeter), new AtomicLong());
        }

        private static Bucket createBucket(final long rateLimit, final TimeMeter timeMeter) {
            final var limit = Bandwidth.builder()
                    .capacity(rateLimit)
                    .refillGreedy(rateLimit, Duration.ofSeconds(1))
                    .build();
            return Bucket.builder()
                    .addLimit(limit)
                    .withCustomTimePrecision(timeMeter)
                    .build();
        }
    }
}

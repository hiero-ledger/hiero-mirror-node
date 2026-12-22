// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.jspecify.annotations.Nullable;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies each endpoint's requests-per-second limit. A consumed token returns only through the bucket's per-second
 * refill. Responses are also limited to {@code maxInflight}, or to the throttle when that is unset, independent of how
 * slowly a client reads, and {@link #afterCompletion} releases the in-flight permit and an opcode trace's memory
 * reservation.
 */
@Named
final class RequestThrottleInterceptor implements HandlerInterceptor {

    static final String REQUEST_FILTER_METRIC = "hiero.mirror.web3.request.filter";

    private static final String IN_FLIGHT_ATTRIBUTE = RequestThrottleInterceptor.class.getName() + ".inFlight";
    private static final String REASON = "reason";
    private static final String CONCURRENT_REQUEST_LIMIT_EXCEEDED = "Concurrent request limit exceeded";
    private static final String REQUEST_PER_SECOND_LIMIT_EXCEEDED = "Requests per second rate limit exceeded";

    private final Map<ApiEndpointName, EndpointThrottle> throttles = new ConcurrentHashMap<>();
    private final Counter inFlightRejections;
    private final Counter throttleRejections;
    private final TraceMemoryBudget traceMemoryBudget;
    private final Web3Properties web3Properties;
    private final TimeMeter timeMeter;

    @Inject
    RequestThrottleInterceptor(
            final TraceMemoryBudget traceMemoryBudget,
            final Web3Properties web3Properties,
            final MeterRegistry meterRegistry) {
        this(traceMemoryBudget, web3Properties, TimeMeter.SYSTEM_NANOTIME, meterRegistry);
    }

    RequestThrottleInterceptor(
            final TraceMemoryBudget traceMemoryBudget,
            final Web3Properties web3Properties,
            final TimeMeter timeMeter,
            final MeterRegistry meterRegistry) {
        this.traceMemoryBudget = traceMemoryBudget;
        this.web3Properties = web3Properties;
        this.timeMeter = timeMeter;
        this.inFlightRejections = rejectionCounter(meterRegistry, "IN_FLIGHT");
        this.throttleRejections = rejectionCounter(meterRegistry, "THROTTLE");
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
        if (request.getDispatcherType() != DispatcherType.REQUEST) {
            // An async re-dispatch re-enters this method. The initial request already holds the permit.
            return true;
        }
        if (!(request.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String requestMapping)) {
            return true;
        }

        final var endpoint = ApiEndpointName.fromPath(requestMapping);
        if (endpoint == null) {
            return true;
        }

        if (endpoint == ApiEndpointName.OPCODES) {
            // Only an opcode trace parks a reservation, and only until this request completes.
            request.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
        }

        final var requestProperties = web3Properties.getApi(endpoint).getRequest();
        final long rateLimit = requestProperties.getThrottle();
        if (rateLimit == 0) {
            return true;
        }

        final int inFlightLimit = requestProperties.inFlightLimit();
        final var throttle = throttles.computeIfAbsent(
                endpoint, ignored -> new EndpointThrottle(rateLimit, inFlightLimit, timeMeter));
        final var semaphore = throttle.inFlight();
        if (semaphore != null && !acquireInFlight(request, semaphore)) {
            inFlightRejections.increment();
            throw new ThrottleException(CONCURRENT_REQUEST_LIMIT_EXCEEDED);
        }

        if (!throttle.bucket().tryConsume(1)) {
            releaseInFlight(request);
            throttleRejections.increment();
            throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
        }
        return true;
    }

    private static Counter rejectionCounter(final MeterRegistry meterRegistry, final String reason) {
        return Counter.builder(REQUEST_FILTER_METRIC)
                .description("Requests rejected by the endpoint admission limit")
                .tag(REASON, reason)
                .register(meterRegistry);
    }

    private boolean acquireInFlight(final HttpServletRequest request, final Semaphore semaphore) {
        try {
            if (!semaphore.tryAcquire(1, TimeUnit.SECONDS)) {
                return false;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        request.setAttribute(IN_FLIGHT_ATTRIBUTE, semaphore);
        return true;
    }

    private void releaseInFlight(final HttpServletRequest request) {
        if (request.getAttribute(IN_FLIGHT_ATTRIBUTE) instanceof Semaphore semaphore) {
            request.removeAttribute(IN_FLIGHT_ATTRIBUTE);
            semaphore.release();
        }
    }

    /** The rate bucket and the in-flight permits for one endpoint, created together on the first request. */
    private record EndpointThrottle(Bucket bucket, @Nullable Semaphore inFlight) {

        private EndpointThrottle(final long rateLimit, final int inFlightLimit, final TimeMeter timeMeter) {
            this(createBucket(rateLimit, timeMeter), inFlightLimit > 0 ? new Semaphore(inFlightLimit) : null);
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

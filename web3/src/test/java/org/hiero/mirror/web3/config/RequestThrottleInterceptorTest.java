// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.hiero.mirror.web3.config.RequestThrottleInterceptor.REQUEST_FILTER_METRIC;
import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.github.bucket4j.TimeMeter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.ResponseDeadlineException;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

final class RequestThrottleInterceptorTest {

    private RequestThrottleInterceptor interceptor;
    private SimpleMeterRegistry meterRegistry;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private Web3Properties web3Properties;

    @BeforeEach
    void setUp() {
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        web3Properties = new Web3Properties();
        meterRegistry = new SimpleMeterRegistry();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, meterRegistry);
    }

    @Test
    void allowsRequestWithoutKnownEndpoint() {
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, "/unknown");
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
    }

    @Test
    void allowsRequestWhenEndpointThrottleIsDisabled() {
        setEndpointThrottle(OPCODES, 0);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(request.getAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE))
                .isEqualTo(Boolean.TRUE);
    }

    @Test
    void marksOnlyOpcodeRequestsToHoldTheTraceBudget() {
        final var call = new MockHttpServletRequest();
        call.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, CALL.getPath());
        final var prestate = new MockHttpServletRequest();
        prestate.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, PRESTATE.getPath());
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(call, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(prestate, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        assertThat(call.getAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE))
                .isNull();
        assertThat(prestate.getAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE))
                .isNull();
        assertThat(request.getAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE))
                .isEqualTo(Boolean.TRUE);
    }

    @Test
    void throttlesConfiguredEndpoint() {
        setEndpointThrottle(OPCODES, 1);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        interceptor.afterCompletion(request, response, new Object(), null);
        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");
    }

    @Test
    void throttlesEachEndpointUsingItsSeparateBucket() {
        setEndpointThrottle(OPCODES, 1);
        setEndpointThrottle(PRESTATE, 1);

        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        interceptor.afterCompletion(request, response, new Object(), null);
        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");

        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, PRESTATE.getPath());
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        interceptor.afterCompletion(request, response, new Object(), null);
        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");
    }

    @Test
    void limitsInFlightResponsesAfterTheArrivalRateRefills() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(CALL, 2);
        setEndpointThrottle(OPCODES, 2);
        setEndpointThrottle(PRESTATE, 2);

        final var first = opcodeRequestForThrottle();
        final var second = opcodeRequestForThrottle();
        final var third = opcodeRequestForThrottle();
        final var call = new MockHttpServletRequest();
        call.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, CALL.getPath());
        final var prestate = new MockHttpServletRequest();
        prestate.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, PRESTATE.getPath());

        assertThat(interceptor.preHandle(first, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();
        clock.advance(Duration.ofSeconds(1));

        assertThatThrownBy(() -> interceptor.preHandle(third, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Concurrent request limit exceeded");
        assertThat(interceptor.preHandle(call, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(prestate, response, new Object())).isTrue();

        interceptor.afterCompletion(first, response, new Object(), null);
        assertThat(interceptor.preHandle(third, response, new Object())).isTrue();
    }

    @Test
    void limitsInFlightSeparatelyFromTheArrivalRate() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(OPCODES, 1);
        web3Properties.getApi().get(OPCODES).getRequest().setMaxInflight(2);

        final var first = opcodeRequestForThrottle();
        final var second = opcodeRequestForThrottle();
        final var third = opcodeRequestForThrottle();

        assertThat(interceptor.preHandle(first, response, new Object())).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();
        clock.advance(Duration.ofSeconds(1));

        assertThatThrownBy(() -> interceptor.preHandle(third, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Concurrent request limit exceeded");

        interceptor.afterCompletion(first, response, new Object(), null);
        assertThat(interceptor.preHandle(third, response, new Object())).isTrue();
    }

    @Test
    void zeroMaxInflightBypassesTheSemaphore() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(OPCODES, 1);
        web3Properties.getApi().get(OPCODES).getRequest().setMaxInflight(0);

        final var first = opcodeRequestForThrottle();
        final var second = opcodeRequestForThrottle();

        assertThat(interceptor.preHandle(first, response, new Object())).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();
    }

    @Test
    void holdsThePermitUntilThePerSecondRefill() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(OPCODES, 1);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        final var second = new MockHttpServletRequest();
        second.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        // Completing the request does not return the token. The refill does, one second after it was taken.
        clock.advance(Duration.ofMillis(500));
        interceptor.afterCompletion(request, response, new Object(), null);
        assertThatThrownBy(() -> interceptor.preHandle(second, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");

        clock.advance(Duration.ofMillis(500));
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();
    }

    @Test
    void recordsWhyARequestWasRejected() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(OPCODES, 1);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        final var whileInFlight = opcodeRequestForThrottle();
        assertThatThrownBy(() -> interceptor.preHandle(whileInFlight, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Concurrent request limit exceeded");
        assertThat(rejectionCount("IN_FLIGHT")).isEqualTo(1.0);
        assertThat(rejectionCount("THROTTLE")).isZero();

        interceptor.afterCompletion(request, response, new Object(), null);
        assertThatThrownBy(() -> interceptor.preHandle(whileInFlight, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");
        assertThat(rejectionCount("IN_FLIGHT")).isEqualTo(1.0);
        assertThat(rejectionCount("THROTTLE")).isEqualTo(1.0);
    }

    @Test
    void asyncRedispatchKeepsThePermitHeldUntilTheRequestCompletes() {
        final var clock = new ManualTimeMeter();
        interceptor = new RequestThrottleInterceptor(
                new TraceMemoryBudget(new OpcodesProperties()), web3Properties, clock, meterRegistry);
        setEndpointThrottle(OPCODES, 1);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        request.setDispatcherType(DispatcherType.ASYNC);
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        final var next = opcodeRequestForThrottle();
        assertThatThrownBy(() -> interceptor.preHandle(next, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Concurrent request limit exceeded");

        interceptor.afterCompletion(request, response, new Object(), null);
        clock.advance(Duration.ofSeconds(1));
        assertThat(interceptor.preHandle(next, response, new Object())).isTrue();
    }

    @Test
    void releasesRetainedTraceBudgetWhenTheRequestCompletes() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var context = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        context.addOpcodes(new Opcode().memory(List.of("0x00")));
        request.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            budget.retainForResponse(context);

            final var whileResponseIsInFlight = new OpcodeContext(opcodeRequest(), 0, properties, budget);
            whileResponseIsInFlight.addOpcodes(new Opcode().memory(List.of("0x00")));
            assertThat(whileResponseIsInFlight.isTruncated()).isTrue();

            interceptor.afterCompletion(request, response, new Object(), null);

            final var afterCompletion = new OpcodeContext(opcodeRequest(), 0, properties, budget);
            afterCompletion.addOpcodes(new Opcode().memory(List.of("0x00")));
            assertThat(afterCompletion.isTruncated()).isFalse();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void slowReadersCannotGrowHeapBeyondTheConfiguredBudget() throws Exception {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(234);
        final var budget = new TraceMemoryBudget(properties);
        interceptor = new RequestThrottleInterceptor(budget, web3Properties, meterRegistry);
        setEndpointThrottle(OPCODES, 2);
        web3Properties.getApi().get(OPCODES).getResponse().setTimeout(Duration.ofSeconds(10));

        final var first = opcodeRequestForThrottle();
        final var second = opcodeRequestForThrottle();
        first.setServletPath("/api/v1/contracts/results/0.0.2-1/opcodes");
        second.setServletPath("/api/v1/contracts/results/0.0.2-2/opcodes");

        retainTrace(budget, properties, first);
        retainTrace(budget, properties, second);
        assertThat(interceptor.preHandle(first, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();

        final var extra = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        extra.addOpcodes(new Opcode().memory(List.of("0x00")));
        assertThat(extra.isTruncated()).isTrue();

        abortSlowWrite(first);
        abortSlowWrite(second);
        interceptor.afterCompletion(first, response, new Object(), null);
        interceptor.afterCompletion(second, response, new Object(), null);

        final var afterAbort = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        afterAbort.addOpcodes(new Opcode().memory(List.of("0x00")));
        assertThat(afterAbort.isTruncated()).isFalse();
    }

    @Test
    void manySlowReadersCannotGrowRetainedTraceBytesBeyondTheConfiguredBudget() {
        // The shipped opcodes throttle admits this many responses at once. Each held trace tries to capture more
        // than the whole budget, and the clients are still reading, so none of the reservations have been released.
        final int slowReaders = 10;
        final int bytesPerMemoryWord = 117;
        final int budgetBytes = bytesPerMemoryWord * 4;
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(budgetBytes);
        final var budget = new TraceMemoryBudget(properties);
        interceptor = new RequestThrottleInterceptor(budget, web3Properties, meterRegistry);
        setEndpointThrottle(OPCODES, slowReaders);

        final var heldRequests = new ArrayList<MockHttpServletRequest>();
        final var heldTraces = new ArrayList<OpcodeContext>();
        for (int i = 0; i < slowReaders; i++) {
            final var slowRequest = opcodeRequestForThrottle();
            assertThat(interceptor.preHandle(slowRequest, response, new Object()))
                    .isTrue();
            heldRequests.add(slowRequest);
            heldTraces.add(retainTraceCapturing(budget, properties, slowRequest, 8));
        }

        for (int i = 0; i < 15; i++) {
            assertThatThrownBy(() -> interceptor.preHandle(opcodeRequestForThrottle(), response, new Object()))
                    .isInstanceOf(ThrottleException.class)
                    .hasMessageContaining("Concurrent request limit exceeded");
        }

        long retainedBytes = 0;
        for (final var trace : heldTraces) {
            retainedBytes += trace.getCapturedMemoryWords() * bytesPerMemoryWord;
            assertThat(trace.isTruncated()).isTrue();
        }
        assertThat(retainedBytes).isLessThanOrEqualTo(budgetBytes);

        final var whileReadersAreStalled = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        whileReadersAreStalled.addOpcodes(new Opcode().memory(List.of("0x00")));
        assertThat(whileReadersAreStalled.isTruncated()).isTrue();

        for (final var slowRequest : heldRequests) {
            interceptor.afterCompletion(slowRequest, response, new Object(), null);
        }

        final var afterTheSlowReadersFinish = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        afterTheSlowReadersFinish.addOpcodes(new Opcode().memory(List.of("0x00")));
        assertThat(afterTheSlowReadersFinish.isTruncated()).isFalse();
    }

    private void abortSlowWrite(final MockHttpServletRequest slowRequest) throws Exception {
        final var clock = new AtomicLong();
        final var deadlineFilter = new ResponseDeadlineFilter(web3Properties, clock::get, meterRegistry);
        assertThatThrownBy(() -> deadlineFilter.doFilter(
                        slowRequest, new MockHttpServletResponse(), (servletRequest, servletResponse) -> {
                            servletResponse.getOutputStream().write(1);
                            clock.set(Duration.ofSeconds(10).toNanos());
                            servletResponse.getOutputStream().write(2);
                        }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    private void retainTrace(
            final TraceMemoryBudget budget,
            final OpcodesProperties properties,
            final MockHttpServletRequest servletRequest) {
        retainTraceCapturing(budget, properties, servletRequest, 1);
    }

    private OpcodeContext retainTraceCapturing(
            final TraceMemoryBudget budget,
            final OpcodesProperties properties,
            final MockHttpServletRequest servletRequest,
            final int memoryWords) {
        final var context = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        for (int i = 0; i < memoryWords; i++) {
            context.addOpcodes(new Opcode().memory(List.of("0x00")));
        }
        servletRequest.setAttribute(TraceMemoryBudget.RELEASE_ON_COMPLETION_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servletRequest));
        try {
            budget.retainForResponse(context);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        return context;
    }

    private static MockHttpServletRequest opcodeRequestForThrottle() {
        final var servletRequest = new MockHttpServletRequest();
        servletRequest.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
        return servletRequest;
    }

    private static OpcodeRequest opcodeRequest() {
        return new OpcodeRequest(new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), false, true, false);
    }

    private double rejectionCount(final String reason) {
        return meterRegistry
                .get(REQUEST_FILTER_METRIC)
                .tag("reason", reason)
                .counter()
                .count();
    }

    private void setEndpointThrottle(final ApiEndpointName endpoint, final long rateLimit) {
        final var apiProperties = new ApiProperties();
        apiProperties.getRequest().setThrottle(rateLimit);
        web3Properties.getApi().put(endpoint, apiProperties);
    }

    private static final class ManualTimeMeter implements TimeMeter {

        private long nanos;

        @Override
        public long currentTimeNanos() {
            return nanos;
        }

        @Override
        public boolean isWallClockBased() {
            return false;
        }

        private void advance(final Duration duration) {
            nanos += duration.toNanos();
        }
    }
}

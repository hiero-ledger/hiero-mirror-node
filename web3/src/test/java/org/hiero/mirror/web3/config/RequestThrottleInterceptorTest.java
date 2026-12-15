// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import java.time.Instant;
import java.util.List;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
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
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private Web3Properties web3Properties;

    @BeforeEach
    void setUp() {
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        web3Properties = new Web3Properties();
        interceptor = new RequestThrottleInterceptor(new TraceMemoryBudget(new OpcodesProperties()), web3Properties);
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
    }

    @Test
    void throttlesConfiguredEndpoint() {
        setEndpointThrottle(OPCODES, 1);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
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
        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");

        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, PRESTATE.getPath());
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");
    }

    @Test
    void restoresThePermitWhenTheRequestCompletes() {
        setEndpointThrottle(OPCODES, 2);
        request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        final var second = new MockHttpServletRequest();
        second.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
        final var third = new MockHttpServletRequest();
        third.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(interceptor.preHandle(second, response, new Object())).isTrue();
        assertThatThrownBy(() -> interceptor.preHandle(third, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");

        interceptor.afterCompletion(request, response, new Object(), null);
        assertThat(interceptor.preHandle(third, response, new Object())).isTrue();

        // Releasing the same request again must not free a second permit.
        interceptor.afterCompletion(request, response, new Object(), null);
        final var fourth = new MockHttpServletRequest();
        fourth.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
        assertThatThrownBy(() -> interceptor.preHandle(fourth, response, new Object()))
                .isInstanceOf(ThrottleException.class)
                .hasMessageContaining("Requests per second rate limit exceeded");
    }

    @Test
    void releasesRetainedTraceBudgetWhenTheRequestCompletes() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(117);
        final var budget = new TraceMemoryBudget(properties);
        final var context = new OpcodeContext(opcodeRequest(), 0, properties, budget);
        context.addOpcodes(new Opcode().memory(List.of("0x00")));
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

    private static OpcodeRequest opcodeRequest() {
        return new OpcodeRequest(new TransactionIdParameter(EntityId.EMPTY, Instant.EPOCH), false, true, false);
    }

    private void setEndpointThrottle(final ApiEndpointName endpoint, final long rateLimit) {
        final var apiProperties = new ApiProperties();
        apiProperties.getRequest().setThrottle(rateLimit);
        web3Properties.getApi().put(endpoint, apiProperties);
    }
}

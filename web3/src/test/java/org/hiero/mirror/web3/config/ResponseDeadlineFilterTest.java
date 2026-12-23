// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.exception.ResponseDeadlineException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(OutputCaptureExtension.class)
final class ResponseDeadlineFilterTest {

    private final AtomicLong clock = new AtomicLong();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private SimpleMeterRegistry meterRegistry;
    private Web3Properties web3Properties;
    private ResponseDeadlineFilter filter;

    @BeforeEach
    void setUp() {
        web3Properties = new Web3Properties();
        setTimeout(CALL, Duration.ofSeconds(4));
        setTimeout(OPCODES, Duration.ofSeconds(10));
        setTimeout(PRESTATE, Duration.ofSeconds(4));
        meterRegistry = new SimpleMeterRegistry();
        filter = new ResponseDeadlineFilter(web3Properties, clock::get, meterRegistry);
    }

    @Test
    void abortsAnOpcodeWriteWhenTheResponseTimeoutElapses() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(10).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
        assertThat(meterRegistry
                        .get(RequestThrottleInterceptor.REQUEST_FILTER_METRIC)
                        .tag("reason", "DEADLINE")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    void abortsAPrestateFlushWhenTheResponseTimeoutElapses() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/prestate");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(4).toNanos());
                    servletResponse.getOutputStream().flush();
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @Test
    void abortsACallWriteWhenTheResponseTimeoutElapses() throws Exception {
        final var request = request("/api/v1/contracts/call");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(4).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @Test
    void startsTheDeadlineAtTheFirstWrite() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    clock.set(Duration.ofSeconds(9).toNanos());
                    servletResponse.getOutputStream().flush();
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(19).toNanos() - 1);
                    servletResponse.getOutputStream().write(2);
                    clock.set(Duration.ofSeconds(19).toNanos());
                    servletResponse.getOutputStream().write(3);
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
        assertThat(response.getContentAsByteArray()).containsExactly(1, 2);
    }

    @Test
    void deliversAnErrorResponseWrittenAfterAProcessingTimeout() throws Exception {
        final var request = request("/api/v1/contracts/call");

        filter.doFilter(request, response, (servletRequest, servletResponse) -> {
            clock.set(Duration.ofSeconds(4).toNanos());
            ((HttpServletResponse) servletResponse).setStatus(503);
            servletResponse.getOutputStream().write(1);
        });
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsByteArray()).containsExactly(1);
    }

    @Test
    void abortsWritesThroughTheWriter() throws Exception {
        final var request = request("/api/v1/contracts/call");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    final var writer = servletResponse.getWriter();
                    writer.write("a");
                    writer.flush();
                    clock.set(Duration.ofSeconds(4).toNanos());
                    writer.write("b");
                    writer.flush();
                    assertThat(writer.checkError()).isTrue();
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
        assertThat(response.getContentAsString()).isEqualTo("a");
    }

    @Test
    void flushesUnflushedWriterOutputWhenTheRequestCompletes() throws Exception {
        filter.doFilter(
                request("/api/v1/contracts/call"),
                response,
                (servletRequest, servletResponse) -> servletResponse.getWriter().write("ok"));

        assertThat(response.getContentAsString()).isEqualTo("ok");
    }

    @Test
    void flushBufferFlushesTheWriter() throws Exception {
        filter.doFilter(request("/api/v1/contracts/call"), response, (servletRequest, servletResponse) -> {
            servletResponse.getWriter().write("ok");
            servletResponse.flushBuffer();
            assertThat(response.getContentAsString()).isEqualTo("ok");
            assertThat(response.isCommitted()).isTrue();
        });
    }

    @Test
    void closeClosesTheUnderlyingStream() throws Exception {
        final var outputStream = mock(ServletOutputStream.class);
        final var underlying = new HttpServletResponseWrapper(response) {
            @Override
            public ServletOutputStream getOutputStream() {
                return outputStream;
            }
        };

        filter.doFilter(
                request("/api/v1/contracts/call"),
                underlying,
                (servletRequest, servletResponse) ->
                        servletResponse.getOutputStream().close());

        verify(outputStream).close();
    }

    @Test
    void rejectsMixingTheOutputStreamAndTheWriter() throws Exception {
        filter.doFilter(request("/api/v1/contracts/call"), response, (servletRequest, servletResponse) -> {
            servletResponse.getOutputStream();
            assertThatThrownBy(servletResponse::getWriter).isInstanceOf(IllegalStateException.class);
        });
        filter.doFilter(
                request("/api/v1/contracts/call"), new MockHttpServletResponse(), (servletRequest, servletResponse) -> {
                    servletResponse.getWriter();
                    assertThatThrownBy(servletResponse::getOutputStream).isInstanceOf(IllegalStateException.class);
                });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/api/v1/contracts/results/0.0.2-1/opcodes;a=b",
                "/api/v1/contracts/results/0.0.2-1/%6Fpcodes",
            })
    void appliesTheDeadlineAfterTheHandlerMappingSetsTheEndpoint() throws Exception {
        final var request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/contracts/results/0.0.2-1/opcodes");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletRequest.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(10).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/api/v1/contracts/results/0.0.2-1/opcodes;a=b",
                "/api/v1/contracts/results/0.0.2-1/%6Fpcodes",
            })
    void abortsWritesForRequestUrisThatRouteToAnEndpoint(final String requestUri) throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");
        request.setRequestURI(requestUri);

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(10).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @Test
    void writesTheMappedErrorBodyAfterTheDeadline() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");

        filter.doFilter(request, response, (servletRequest, servletResponse) -> {
            servletResponse.getOutputStream().write(1);
            clock.set(Duration.ofSeconds(10).toNanos());
            assertThatThrownBy(() -> servletResponse.getOutputStream().write(2))
                    .isInstanceOf(ResponseDeadlineException.class);
            ((HttpServletResponse) servletResponse).setStatus(503);
            servletResponse.getOutputStream().write(9);
        });

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsByteArray()).containsExactly(1, 9);
        assertThat(meterRegistry
                        .get(RequestThrottleInterceptor.REQUEST_FILTER_METRIC)
                        .tag("reason", "DEADLINE")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    void logsTheDeadlineFailureInLoggingFilter(final CapturedOutput output) throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");
        final var loggingFilter = new LoggingFilter(web3Properties);
        response.setStatus(200);
        response.setHeader("Cache-Control", "public, max-age=600");

        assertThatThrownBy(() -> loggingFilter.doFilter(
                        request,
                        response,
                        (servletRequest, servletResponse) ->
                                filter.doFilter(servletRequest, servletResponse, (innerRequest, innerResponse) -> {
                                    innerResponse.getOutputStream().write(1);
                                    clock.set(Duration.ofSeconds(10).toNanos());
                                    innerResponse.getOutputStream().write(2);
                                })))
                .isInstanceOf(ResponseDeadlineException.class)
                .hasMessageContaining("Response time limit exceeded");
        assertThat(response.getContentAsByteArray()).containsExactly(1);
        assertThat(output.getOut()).contains("200 Response time limit exceeded");
    }

    @Test
    void leavesUnknownPathsUnbounded() throws Exception {
        final var request = request("/actuator/health");

        filter.doFilter(request, response, (servletRequest, servletResponse) -> {
            clock.set(Duration.ofSeconds(30).toNanos());
            servletResponse.getOutputStream().write(1);
            assertThat(response.getContentAsByteArray()).containsExactly(1);
        });
    }

    @Test
    void leavesAnEndpointWithZeroThrottleUnbounded() throws Exception {
        web3Properties.getApi().get(CALL).getRequest().setThrottle(0);
        final var request = request("/api/v1/contracts/call");

        filter.doFilter(request, response, (servletRequest, servletResponse) -> {
            servletResponse.getOutputStream().write(1);
            clock.set(Duration.ofSeconds(4).toNanos());
            servletResponse.getOutputStream().write(2);
            assertThat(response.getContentAsByteArray()).containsExactly(1, 2);
        });
    }

    private void setTimeout(final ApiEndpointName endpoint, final Duration timeout) {
        final var apiProperties = new ApiProperties();
        apiProperties.getRequest().setThrottle(1);
        apiProperties.getResponse().setTimeout(timeout);
        web3Properties.getApi().put(endpoint, apiProperties);
    }

    private static MockHttpServletRequest request(final String path) {
        final var request = new MockHttpServletRequest();
        request.setRequestURI(path);
        request.setServletPath(path);
        if (path.contains("/opcodes")) {
            request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, OPCODES.getPath());
        } else if (path.contains("/prestate")) {
            request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, PRESTATE.getPath());
        } else if (path.endsWith("/call")) {
            request.setAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE, CALL.getPath());
        }
        return request;
    }
}

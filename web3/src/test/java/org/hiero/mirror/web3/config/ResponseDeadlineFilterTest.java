// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.catalina.connector.Response;
import org.apache.catalina.connector.ResponseFacade;
import org.apache.coyote.ActionCode;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

final class ResponseDeadlineFilterTest {

    private final AtomicLong clock = new AtomicLong();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private Web3Properties web3Properties;
    private ResponseDeadlineFilter filter;

    @BeforeEach
    void setUp() {
        web3Properties = new Web3Properties();
        setTimeout(CALL, Duration.ofSeconds(4));
        setTimeout(OPCODES, Duration.ofSeconds(10));
        setTimeout(PRESTATE, Duration.ofSeconds(4));
        filter = new ResponseDeadlineFilter(web3Properties, clock::get);
    }

    @AfterEach
    void tearDown() {
        filter.shutdown();
    }

    @Test
    void abortsAnOpcodeWriteWhenTheResponseTimeoutElapses() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(10).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @Test
    void abortsAPrestateFlushWhenTheResponseTimeoutElapses() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/prestate");

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(4).toNanos());
                    servletResponse.getOutputStream().flush();
                }))
                .isInstanceOf(IOException.class)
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
                .isInstanceOf(IOException.class)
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
                .isInstanceOf(IOException.class)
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
                .isInstanceOf(IOException.class)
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
    void abortsWritesForRequestUrisThatRouteToAnEndpoint(final String requestUri) throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");
        request.setRequestURI(requestUri);

        assertThatThrownBy(() -> filter.doFilter(request, response, (servletRequest, servletResponse) -> {
                    servletResponse.getOutputStream().write(1);
                    clock.set(Duration.ofSeconds(10).toNanos());
                    servletResponse.getOutputStream().write(2);
                }))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Response time limit exceeded");
    }

    @Test
    void closesTheResponseStreamWhenAWriteStaysBlockedPastTheDeadline() throws Exception {
        setTimeout(CALL, Duration.ofMillis(200));
        final var blockedResponse = new BlockingResponse();
        final var failure = new AtomicReference<Throwable>();

        final var requestThread = new Thread(() -> {
            try {
                filter.doFilter(
                        request("/api/v1/contracts/call"),
                        blockedResponse,
                        (servletRequest, servletResponse) ->
                                servletResponse.getOutputStream().write(1));
            } catch (final Throwable t) {
                failure.set(t);
            }
        });
        requestThread.start();
        assertThat(blockedResponse.writeStarted.await(5, TimeUnit.SECONDS)).isTrue();
        requestThread.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(requestThread.isAlive()).isFalse();
        assertThat(blockedResponse.closed).isTrue();
        assertThat(failure.get()).isInstanceOf(IOException.class);
    }

    @Test
    void doesNotCloseTheResponseStreamAfterTheRequestFinishes() throws Exception {
        setTimeout(CALL, Duration.ofMillis(200));
        final var closed = new AtomicBoolean();
        final var trackedResponse = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                final var delegate = super.getOutputStream();
                return new ServletOutputStream() {
                    @Override
                    public void write(final int b) throws IOException {
                        delegate.write(b);
                    }

                    @Override
                    public void close() throws IOException {
                        closed.set(true);
                        delegate.close();
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(final WriteListener writeListener) {
                        // Blocking writes only.
                    }
                };
            }
        };

        filter.doFilter(request("/api/v1/contracts/call"), trackedResponse, (servletRequest, servletResponse) -> {
            servletResponse.getOutputStream().write(1);
        });
        Thread.sleep(400);

        assertThat(closed).isFalse();
        assertThat(trackedResponse.getContentAsByteArray()).containsExactly(1);
    }

    @Test
    void rethrowsTheDeadlineFailureAfterLoggingFilterSwallowsIt() throws Exception {
        final var request = request("/api/v1/contracts/results/0.0.2-1/opcodes");
        final var loggingFilter = new LoggingFilter(web3Properties);
        response.setStatus(200);
        response.setHeader("Cache-Control", "public, max-age=600");

        assertThatThrownBy(() -> filter.doFilter(
                        request,
                        response,
                        (servletRequest, servletResponse) -> loggingFilter.doFilter(
                                servletRequest, servletResponse, (innerRequest, innerResponse) -> {
                                    innerResponse.getOutputStream().write(1);
                                    clock.set(Duration.ofSeconds(10).toNanos());
                                    innerResponse.getOutputStream().write(2);
                                })))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Response time limit exceeded");
        assertThat(response.getContentAsByteArray()).containsExactly(1);
    }

    @Test
    void closesTheTomcatConnectionWhenTheDeadlinePasses() throws Exception {
        final var catalinaResponse = mock(Response.class);
        final var coyoteResponse = mock(org.apache.coyote.Response.class);
        final var outputStream = mock(ServletOutputStream.class);
        when(catalinaResponse.getOutputStream()).thenReturn(outputStream);
        when(catalinaResponse.getCoyoteResponse()).thenReturn(coyoteResponse);
        final var facade = new ResponseFacade(catalinaResponse);

        assertThatThrownBy(() -> filter.doFilter(
                        request("/api/v1/contracts/call"), facade, (servletRequest, servletResponse) -> {
                            servletResponse.getOutputStream().write(1);
                            clock.set(Duration.ofSeconds(4).toNanos());
                            servletResponse.getOutputStream().write(2);
                        }))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Response time limit exceeded");
        verify(coyoteResponse).action(ActionCode.CLOSE_NOW, null);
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

    private void setTimeout(final ApiEndpointName endpoint, final Duration timeout) {
        final var apiProperties = new ApiProperties();
        apiProperties.getResponse().setTimeout(timeout);
        web3Properties.getApi().put(endpoint, apiProperties);
    }

    /** A response whose writes block until the stream is closed, like a client that stops reading. */
    private static final class BlockingResponse extends MockHttpServletResponse {

        private final CountDownLatch writeStarted = new CountDownLatch(1);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private volatile boolean closed;

        @Override
        public ServletOutputStream getOutputStream() {
            return new ServletOutputStream() {
                @Override
                public void write(final int b) throws IOException {
                    writeStarted.countDown();
                    try {
                        if (!closedLatch.await(10, TimeUnit.SECONDS)) {
                            throw new IOException("Write stayed blocked");
                        }
                    } catch (final InterruptedException e) {
                        throw new IOException(e);
                    }
                    throw new IOException("Stream closed");
                }

                @Override
                public void close() {
                    closed = true;
                    closedLatch.countDown();
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(final WriteListener writeListener) {
                    // Blocking writes only.
                }
            };
        }
    }

    private static MockHttpServletRequest request(final String path) {
        final var request = new MockHttpServletRequest();
        request.setRequestURI(path);
        request.setServletPath(path);
        return request;
    }
}

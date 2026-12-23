// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.function.LongSupplier;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.exception.ResponseDeadlineException;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Aborts a response that is still being written when the endpoint response timeout has elapsed since its first write.
 * An endpoint whose throttle is zero is left unbounded, matching the interceptor. The deadline is checked on every
 * write and flush. The handler mapping sets the endpoint on the request after this filter starts, so the timeout is
 * read from {@code BEST_MATCHING_PATTERN_ATTRIBUTE} on the first write. The stream throws
 * {@link ResponseDeadlineException}, which {@code GenericControllerAdvice} maps to 503.
 * {@link LoggingFilter} runs outside this filter, records that failure, and rethrows the exception so the container
 * closes a response whose status was already sent. Ending the request releases the in-flight permit and the trace
 * memory reservation.
 */
@Named
final class ResponseDeadlineFilter extends OncePerRequestFilter implements Ordered {

    private static final String RESPONSE_TIME_LIMIT_EXCEEDED = "Response time limit exceeded";

    private final Counter deadlineAborts;
    private final LongSupplier nanoTime;
    private final Web3Properties web3Properties;

    @Inject
    ResponseDeadlineFilter(final Web3Properties web3Properties, final MeterRegistry meterRegistry) {
        this(web3Properties, System::nanoTime, meterRegistry);
    }

    ResponseDeadlineFilter(
            final Web3Properties web3Properties, final LongSupplier nanoTime, final MeterRegistry meterRegistry) {
        this.web3Properties = web3Properties;
        this.nanoTime = nanoTime;
        this.deadlineAborts = Counter.builder(RequestThrottleInterceptor.REQUEST_FILTER_METRIC)
                .description("Requests rejected by the endpoint admission limit")
                .tag("reason", "DEADLINE")
                .register(meterRegistry);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request, final HttpServletResponse response, final FilterChain filterChain)
            throws IOException, ServletException {
        final var deadlineResponse = new DeadlineResponse(response, () -> timeoutNanos(request), nanoTime);
        try {
            filterChain.doFilter(request, deadlineResponse);
            deadlineResponse.flushWriter();
        } catch (final IOException | ServletException | RuntimeException e) {
            if (!deadlineResponse.timedOut()) {
                throw e;
            }
        }
        if (deadlineResponse.timedOut()) {
            deadlineAborts.increment();
            if (response.getStatus() < 400) {
                throw new ResponseDeadlineException(RESPONSE_TIME_LIMIT_EXCEEDED);
            }
        }
    }

    /**
     * The handler mapping attribute is unset when this filter starts. A write happens after the mapping, so the
     * endpoint, and whether its throttle leaves the response unbounded, are read at that point.
     */
    private long timeoutNanos(final HttpServletRequest request) {
        if (!(request.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String uri)) {
            return 0L;
        }

        final var endpoint = ApiEndpointName.fromPath(uri);
        if (endpoint == null || web3Properties.getApi(endpoint).getRequest().getThrottle() == 0) {
            return 0L;
        }

        return web3Properties.getApi(endpoint).getResponse().getTimeout().toNanos();
    }

    private static final class DeadlineResponse extends HttpServletResponseWrapper {

        private final LongSupplier timeout;
        private final LongSupplier nanoTime;
        private DeadlineServletOutputStream outputStream;
        private PrintWriter writer;

        private DeadlineResponse(
                final HttpServletResponse response, final LongSupplier timeout, final LongSupplier nanoTime) {
            super(response);
            this.timeout = timeout;
            this.nanoTime = nanoTime;
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (writer != null) {
                throw new IllegalStateException("getWriter() has already been called for this response");
            }
            return deadlineStream();
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                if (outputStream != null) {
                    throw new IllegalStateException("getOutputStream() has already been called for this response");
                }
                final var encoding = getCharacterEncoding();
                final var charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
                writer = new PrintWriter(new OutputStreamWriter(deadlineStream(), charset), false);
            }
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            flushWriter();
            super.flushBuffer();
        }

        /** The container flushes only its own writer, so text still buffered in this one would otherwise be lost. */
        private void flushWriter() {
            if (writer != null) {
                writer.flush();
            }
        }

        private boolean timedOut() {
            return outputStream != null && outputStream.expired;
        }

        private DeadlineServletOutputStream deadlineStream() throws IOException {
            if (outputStream == null) {
                outputStream = new DeadlineServletOutputStream(super.getOutputStream(), this, timeout, nanoTime);
            }
            return outputStream;
        }
    }

    /**
     * Starts the deadline at the first write, so request processing does not consume the time allowed for writing,
     * and an error response written after a processing timeout is still delivered.
     */
    private static final class DeadlineServletOutputStream extends ServletOutputStream {

        private final ServletOutputStream delegate;
        private final HttpServletResponse response;
        private final LongSupplier timeout;
        private final LongSupplier nanoTime;
        private boolean started;
        private long timeoutNanos;
        private long deadlineNanos;
        private boolean expired;

        private DeadlineServletOutputStream(
                final ServletOutputStream delegate,
                final HttpServletResponse response,
                final LongSupplier timeout,
                final LongSupplier nanoTime) {
            this.delegate = delegate;
            this.response = response;
            this.timeout = timeout;
            this.nanoTime = nanoTime;
        }

        @Override
        public void write(final int b) throws IOException {
            checkDeadline();
            delegate.write(b);
        }

        @Override
        public void write(final byte[] bytes, final int offset, final int length) throws IOException {
            checkDeadline();
            delegate.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            if (started) {
                checkDeadline();
            }
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(final WriteListener writeListener) {
            delegate.setWriteListener(writeListener);
        }

        private void checkDeadline() {
            final long now = nanoTime.getAsLong();
            if (!started) {
                started = true;
                timeoutNanos = timeout.getAsLong();
                deadlineNanos = now + timeoutNanos;
            } else if (timeoutNanos > 0 && (expired || now - deadlineNanos >= 0)) {
                expired = true;
                if (response.getStatus() < 400) {
                    throw new ResponseDeadlineException(RESPONSE_TIME_LIMIT_EXCEEDED);
                }
            }
        }
    }
}

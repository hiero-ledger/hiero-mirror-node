// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import jakarta.annotation.PreDestroy;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.apache.catalina.connector.ResponseFacade;
import org.apache.catalina.connector.TomcatConnections;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.WebUtils;

/**
 * Aborts a response that is still being written when the endpoint response timeout has elapsed since its first write.
 * The deadline is also enforced while a write is blocked: when it passes, the response stream is closed, which fails
 * the blocked write. {@link LoggingFilter} catches exceptions from the rest of the chain, so this filter runs outside
 * it, records the timeout, closes the Tomcat connection, and rethrows. The partial body is then not finished as a
 * normal response. Ending the request releases the in-flight permit and the trace memory reservation.
 */
@Named
final class ResponseDeadlineFilter extends OncePerRequestFilter implements Ordered {

    private static final String RESPONSE_TIME_LIMIT_EXCEEDED = "Response time limit exceeded";

    private final LongSupplier nanoTime;
    private final ScheduledExecutorService scheduler;
    private final Web3Properties web3Properties;

    @Inject
    ResponseDeadlineFilter(final Web3Properties web3Properties) {
        this(web3Properties, System::nanoTime, newScheduler());
    }

    ResponseDeadlineFilter(final Web3Properties web3Properties, final LongSupplier nanoTime) {
        this(web3Properties, nanoTime, newScheduler());
    }

    ResponseDeadlineFilter(
            final Web3Properties web3Properties,
            final LongSupplier nanoTime,
            final ScheduledExecutorService scheduler) {
        this.web3Properties = web3Properties;
        this.nanoTime = nanoTime;
        this.scheduler = scheduler;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request, final HttpServletResponse response, final FilterChain filterChain)
            throws IOException, ServletException {
        final var endpoint = ApiEndpointName.fromUri(path(request));
        if (endpoint == null) {
            filterChain.doFilter(request, response);
            return;
        }

        final long timeoutNanos =
                web3Properties.getApi(endpoint).getResponse().getTimeout().toNanos();
        final var deadlineResponse = new DeadlineResponse(response, timeoutNanos, nanoTime, scheduler);
        try {
            filterChain.doFilter(request, deadlineResponse);
            deadlineResponse.flushWriter();
        } catch (final IOException | ServletException | RuntimeException e) {
            deadlineResponse.finish();
            if (deadlineResponse.timedOut()) {
                abort(response);
                throw new IOException(RESPONSE_TIME_LIMIT_EXCEEDED, e);
            }
            throw e;
        } finally {
            deadlineResponse.finish();
        }
        if (deadlineResponse.timedOut()) {
            abort(response);
            throw new IOException(RESPONSE_TIME_LIMIT_EXCEEDED);
        }
    }

    /**
     * Stops Tomcat from finishing a committed response. Closing the servlet stream flushes the bytes already written
     * and then ends the response normally, which would leave a truncated body looking like a complete success.
     */
    private static void abort(final HttpServletResponse response) {
        final var facade = WebUtils.getNativeResponse(response, ResponseFacade.class);
        if (facade != null) {
            TomcatConnections.closeNow(facade);
        }
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    private static ScheduledExecutorService newScheduler() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            final var thread = new Thread(runnable, "response-deadline");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * The decoded path with path parameters removed, as Spring matches it. The raw request URI could carry
     * {@code ;param} or percent-encoded characters that still route to an endpoint but would not match it here.
     */
    private static String path(final HttpServletRequest request) {
        final var pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }

    private static final class DeadlineResponse extends HttpServletResponseWrapper {

        private final long timeoutNanos;
        private final LongSupplier nanoTime;
        private final ScheduledExecutorService scheduler;
        private DeadlineServletOutputStream outputStream;
        private PrintWriter writer;

        private DeadlineResponse(
                final HttpServletResponse response,
                final long timeoutNanos,
                final LongSupplier nanoTime,
                final ScheduledExecutorService scheduler) {
            super(response);
            this.timeoutNanos = timeoutNanos;
            this.nanoTime = nanoTime;
            this.scheduler = scheduler;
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

        private void finish() {
            if (outputStream != null) {
                outputStream.finish();
            }
        }

        private boolean timedOut() {
            return outputStream != null && outputStream.expired;
        }

        private DeadlineServletOutputStream deadlineStream() throws IOException {
            if (outputStream == null) {
                outputStream =
                        new DeadlineServletOutputStream(super.getOutputStream(), timeoutNanos, nanoTime, scheduler);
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
        private final long timeoutNanos;
        private final LongSupplier nanoTime;
        private final ScheduledExecutorService scheduler;
        private boolean started;
        private long deadlineNanos;
        private ScheduledFuture<?> expiry;
        private volatile boolean expired;
        private boolean finished;

        private DeadlineServletOutputStream(
                final ServletOutputStream delegate,
                final long timeoutNanos,
                final LongSupplier nanoTime,
                final ScheduledExecutorService scheduler) {
            this.delegate = delegate;
            this.timeoutNanos = timeoutNanos;
            this.nanoTime = nanoTime;
            this.scheduler = scheduler;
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

        private void checkDeadline() throws IOException {
            final long now = nanoTime.getAsLong();
            if (!started) {
                start(now);
            } else if (expired || now - deadlineNanos >= 0) {
                expired = true;
                throw new IOException(RESPONSE_TIME_LIMIT_EXCEEDED);
            }
        }

        private synchronized void start(final long now) {
            if (started) {
                return;
            }
            started = true;
            deadlineNanos = now + timeoutNanos;
            if (!finished) {
                expiry = scheduler.schedule(this::expire, timeoutNanos, TimeUnit.NANOSECONDS);
            }
        }

        /**
         * Closes the response stream so a write that is still blocked fails now, rather than when the container's own
         * write timeout eventually ends it. Does nothing once the request has finished, because the container may
         * already have reused the response.
         */
        private synchronized void expire() {
            if (finished) {
                return;
            }
            expired = true;
            try {
                delegate.close();
            } catch (final IOException _) {
                // The blocked write fails on its own once the stream is closed.
            }
        }

        private synchronized void finish() {
            finished = true;
            if (expiry != null) {
                expiry.cancel(false);
            }
        }
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.contracts.execution.traceability;

import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.Semaphore;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Shared byte budget across all in-flight opcode traces; see {@link OpcodeContext#addOpcodes}. A trace's reservation
 * stays held until the response is written or the request ends, because the response keeps the trace reachable after
 * the service method returns.
 */
@Named
public class TraceMemoryBudget {

    /**
     * Set on a request whose completion releases any trace reservation parked on it. A request without this mark, such
     * as the mock request a Spring test binds, releases the reservation as soon as the trace is captured.
     */
    public static final String RELEASE_ON_COMPLETION_ATTRIBUTE =
            TraceMemoryBudget.class.getName() + ".releaseOnCompletion";

    private static final String REQUEST_ATTRIBUTE = TraceMemoryBudget.class.getName();

    private final Semaphore budget;

    public TraceMemoryBudget(final OpcodesProperties properties) {
        this.budget = new Semaphore(properties.getMaxConcurrentTraceBytes());
    }

    /**
     * Releases a reservation parked by {@link #retainForResponse}. Idempotent.
     */
    public void release(final HttpServletRequest request) {
        if (request.getAttribute(REQUEST_ATTRIBUTE) instanceof OpcodeContext opcodeContext) {
            request.removeAttribute(REQUEST_ATTRIBUTE);
            opcodeContext.releaseReservedBudget();
        }
    }

    /**
     * Parks {@code opcodeContext} on the current request when that request is marked to release the reservation on
     * completion. Otherwise releases immediately, so a trace captured outside that request lifecycle cannot hold the
     * budget after the caller returns. The world updater and preloaded actions are dropped first: they are needed only
     * while the trace is built, and they are not part of the response.
     */
    public void retainForResponse(final OpcodeContext opcodeContext) {
        opcodeContext.setRootProxyWorldUpdater(null);
        opcodeContext.getActionsByDepth().clear();
        opcodeContext.getPrecompileCallCountByDepth().clear();
        final var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)
                || servletAttributes.getRequest().getAttribute(RELEASE_ON_COMPLETION_ATTRIBUTE) == null) {
            opcodeContext.releaseReservedBudget();
            return;
        }
        final var request = servletAttributes.getRequest();
        release(request);
        request.setAttribute(REQUEST_ATTRIBUTE, opcodeContext);
    }

    /** A fresh, never-shared budget, so unrelated usage can never exhaust it. */
    static TraceMemoryBudget unlimited() {
        return new TraceMemoryBudget(unlimitedProperties());
    }

    private static OpcodesProperties unlimitedProperties() {
        final var properties = new OpcodesProperties();
        properties.setMaxConcurrentTraceBytes(Integer.MAX_VALUE);
        return properties;
    }

    boolean tryReserve(final int bytes) {
        return bytes <= 0 || budget.tryAcquire(bytes);
    }

    void release(final int bytes) {
        if (bytes > 0) {
            budget.release(bytes);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import jakarta.inject.Named;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rejects unused HTTP methods before Spring's {@code FormContentFilter} can read a PUT, PATCH, or DELETE body.
 * Web3 implements GET and POST only; HEAD and OPTIONS remain allowed for probes and CORS preflight.
 */
@Named
@NullMarked
@Order(Ordered.HIGHEST_PRECEDENCE)
final class UnsupportedHttpMethodFilter extends OncePerRequestFilter {

    private static final String ALLOW = "GET, HEAD, OPTIONS, POST";
    private static final Set<String> ALLOWED_METHODS =
            Set.of(HttpMethod.GET.name(), HttpMethod.HEAD.name(), HttpMethod.OPTIONS.name(), HttpMethod.POST.name());

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!ALLOWED_METHODS.contains(request.getMethod())) {
            response.setHeader(HttpHeaders.ALLOW, ALLOW);
            response.setStatus(HttpStatus.METHOD_NOT_ALLOWED.value());
            return;
        }

        filterChain.doFilter(request, response);
    }
}

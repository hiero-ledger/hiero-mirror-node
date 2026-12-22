// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletInputStream;
import lombok.SneakyThrows;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

final class UnsupportedHttpMethodFilterTest {

    private final UnsupportedHttpMethodFilter filter = new UnsupportedHttpMethodFilter();

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "OPTIONS", "POST"})
    @SneakyThrows
    void allowsImplementedMethods(String method) {
        final var request = new MockHttpServletRequest(method, "/api/v1/contracts/call");
        final var response = new MockHttpServletResponse();
        final var chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETE", "PATCH", "PUT"})
    @SneakyThrows
    void rejectsUnusedMethodsWithoutReadingTheBody(String method) {
        final var request = new MockHttpServletRequest(method, "/api/v1/contracts/call") {
            @Override
            public ServletInputStream getInputStream() {
                throw new AssertionError("request body must not be read");
            }
        };
        request.setContentType("application/x-www-form-urlencoded");
        request.setContent("a=b".getBytes());
        final var response = new MockHttpServletResponse();
        final var chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED.value());
        assertThat(response.getHeader(HttpHeaders.ALLOW)).isEqualTo("GET, HEAD, OPTIONS, POST");
    }
}

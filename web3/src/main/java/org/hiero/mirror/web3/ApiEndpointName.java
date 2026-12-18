// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3;

import java.util.EnumSet;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum ApiEndpointName {
    CALL("/api/v1/contracts/call"),
    /**
     * Response header defaults merged into the other endpoints. Not a request path.
     */
    DEFAULT(null),
    OPCODES("/api/v1/contracts/results/{transactionIdOrHash}/opcodes"),
    PRESTATE("/api/v1/contracts/results/{transactionIdOrHash}/prestate"),
    SIMULATE("/api/v1/contracts/simulate");

    private static final Map<String, ApiEndpointName> PATHS = EnumSet.allOf(ApiEndpointName.class).stream()
            .filter(endpoint -> endpoint.path != null)
            .collect(Collectors.toMap(ApiEndpointName::getPath, Function.identity()));

    @Getter
    private final String path;

    public static ApiEndpointName fromPath(String path) {
        return PATHS.getOrDefault(path, null);
    }

    public static ApiEndpointName fromUri(final String uri) {
        if (uri == null) {
            return null;
        }
        for (final var endpoint : values()) {
            if (endpoint.matches(uri)) {
                return endpoint;
            }
        }
        return null;
    }

    private boolean matches(final String uri) {
        if (path == null) {
            return false;
        }

        final int variable = path.indexOf('{');
        if (variable < 0) {
            return path.equals(uri);
        }

        final var prefix = path.substring(0, variable);
        final var suffix = path.substring(path.indexOf('}', variable) + 1);
        return uri.startsWith(prefix) && uri.endsWith(suffix) && uri.length() > prefix.length() + suffix.length();
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import lombok.experimental.UtilityClass;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Requires {@code Accept-Encoding: gzip} for large opcode/prestate responses so clients receive compressed payloads.
 */
@UtilityClass
final class GzipEncoding {

    static final String MISSING_GZIP_HEADER_MESSAGE = "Accept-Encoding: gzip header is required";

    private static final String GZIP = "gzip";
    private static final String QUALITY_PREFIX = "q=";

    static void validate(@Nullable final String acceptEncodingHeader) {
        if (acceptsGzip(acceptEncodingHeader)) {
            return;
        }

        throw HttpClientErrorException.create(
                MISSING_GZIP_HEADER_MESSAGE,
                HttpStatus.NOT_ACCEPTABLE,
                HttpStatus.NOT_ACCEPTABLE.getReasonPhrase(),
                null,
                null,
                null);
    }

    /**
     * Whether the header lists the {@code gzip} coding as acceptable, i.e. without a zero quality value such as
     * {@code gzip;q=0}, which explicitly refuses it.
     */
    private static boolean acceptsGzip(@Nullable final String acceptEncodingHeader) {
        if (acceptEncodingHeader == null) {
            return false;
        }

        for (final var coding : acceptEncodingHeader.split(",")) {
            final var parts = coding.split(";");
            if (GZIP.equalsIgnoreCase(parts[0].trim()) && hasPositiveQuality(parts)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether the coding, split into its name and parameters, is acceptable. A coding without a quality value is, and
     * one with an unparseable quality value is not.
     */
    private static boolean hasPositiveQuality(final String[] parts) {
        for (int i = 1; i < parts.length; i++) {
            final var parameter = parts[i].trim();
            if (!parameter.regionMatches(true, 0, QUALITY_PREFIX, 0, QUALITY_PREFIX.length())) {
                continue;
            }

            try {
                return Double.parseDouble(
                                parameter.substring(QUALITY_PREFIX.length()).trim())
                        > 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        return true;
    }
}

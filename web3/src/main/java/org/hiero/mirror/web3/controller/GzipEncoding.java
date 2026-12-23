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

    static final String GZIP = "gzip";
    static final String MISSING_GZIP_HEADER_MESSAGE = "Accept-Encoding: gzip header is required";

    private static final String QUALITY_PREFIX = "q=";
    private static final String WILDCARD = "*";

    /**
     * Whether the header accepts the {@code gzip} coding: it lists it without a zero quality value such as
     * {@code gzip;q=0}, which explicitly refuses it, or it does not list it at all but accepts any coding with
     * {@code *}.
     */
    static boolean acceptsGzip(@Nullable final String acceptEncodingHeader) {
        if (acceptEncodingHeader == null) {
            return false;
        }

        boolean gzipListed = false;
        boolean wildcard = false;
        for (final var coding : acceptEncodingHeader.split(",")) {
            // A negative limit keeps empty fields, so that a coding with only a delimiter, such as ";", still has a
            // name to look at
            final var parts = coding.split(";", -1);
            final var name = parts[0].trim();
            if (GZIP.equalsIgnoreCase(name)) {
                if (hasPositiveQuality(parts)) {
                    return true;
                }
                gzipListed = true;
            } else if (WILDCARD.equals(name)) {
                wildcard = hasPositiveQuality(parts);
            }
        }

        // The wildcard only stands for the codings the header does not list
        return wildcard && !gzipListed;
    }

    /**
     * Whether the header names the {@code gzip} coding, with any quality value.
     */
    static boolean listsGzip(final String acceptEncodingHeader) {
        for (final var coding : acceptEncodingHeader.split(",")) {
            if (GZIP.equalsIgnoreCase(coding.split(";", -1)[0].trim())) {
                return true;
            }
        }
        return false;
    }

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

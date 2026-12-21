// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpClientErrorException;

final class GzipEncodingTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gzip",
                "GZIP",
                "gzip, deflate, br",
                "br;q=1.0, gzip;q=0.8",
                "gzip; q=0.001",
                "*",
                " * ",
                "*;q=0.1",
                "br, *",
                "deflate;q=0, *;q=0.5",
                "*;q=0, gzip",
                "gzip;q=0, gzip"
            })
    void acceptsGzip(final String acceptEncoding) {
        assertThat(GzipEncoding.acceptsGzip(acceptEncoding)).isTrue();
        assertThatCode(() -> GzipEncoding.validate(acceptEncoding)).doesNotThrowAnyException();
    }

    @Test
    void acceptsGzipIsFalseWithoutHeader() {
        assertThat(GzipEncoding.acceptsGzip(null)).isFalse();
        assertThatThrownBy(() -> GzipEncoding.validate(null))
                .isInstanceOf(HttpClientErrorException.NotAcceptable.class)
                .hasMessageContaining(GzipEncoding.MISSING_GZIP_HEADER_MESSAGE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                ";",
                "br, ;",
                "br",
                "identity",
                "x-gzip",
                "gzip;q=0",
                "gzip;q=abc",
                "*;q=0",
                "*;q=0.000",
                "*;q=abc",
                // The wildcard only stands for the codings that are not listed, and gzip is refused here
                "gzip;q=0, *",
                "*, gzip;q=0",
                "*;q=1, GZIP;q=0.0"
            })
    void doesNotAcceptGzip(final String acceptEncoding) {
        assertThat(GzipEncoding.acceptsGzip(acceptEncoding)).isFalse();
        assertThatThrownBy(() -> GzipEncoding.validate(acceptEncoding))
                .isInstanceOf(HttpClientErrorException.NotAcceptable.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "GZIP;q=0", "br, gzip;q=0.5", " gzip "})
    void listsGzip(final String acceptEncoding) {
        assertThat(GzipEncoding.listsGzip(acceptEncoding)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ";", "br, ;", "*", "br, deflate", "x-gzip"})
    void listsGzipIsFalseWhenNotNamed(final String acceptEncoding) {
        assertThat(GzipEncoding.listsGzip(acceptEncoding)).isFalse();
    }
}

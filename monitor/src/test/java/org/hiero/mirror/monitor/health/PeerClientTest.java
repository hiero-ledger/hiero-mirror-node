// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.hiero.mirror.rest.model.Block;
import org.hiero.mirror.rest.model.BlocksResponse;
import org.hiero.mirror.rest.model.TimestampRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
class PeerClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    @Mock
    private ExchangeFunction exchangeFunction;

    private PeerClient peerClient;

    @BeforeEach
    void setup() {
        final var builder = WebClient.builder().exchangeFunction(exchangeFunction);
        peerClient = new PeerClient("http://peer:8080", builder, Duration.ofMillis(200));
    }

    @Test
    void getTip() {
        respond(HttpStatus.OK, """
                {"blocks":[{"timestamp":{"from":"1700000000.000000001","to":"1700000001.123456789"}}]}
                """);

        StepVerifier.create(peerClient.getTip())
                .expectNext(Instant.ofEpochSecond(1_700_000_001L, 123_456_789L))
                .expectComplete()
                .verify(WAIT);

        final var request = ArgumentCaptor.forClass(ClientRequest.class);
        verify(exchangeFunction).exchange(request.capture());
        assertThat(request.getValue().url()).isEqualTo(URI.create("http://peer:8080/api/v1/blocks?limit=1&order=desc"));
    }

    @Test
    void getTipEmpty() {
        respond(HttpStatus.OK, "{\"blocks\":[]}");
        StepVerifier.create(peerClient.getTip()).expectComplete().verify(WAIT);
    }

    @Test
    void getTipError() {
        when(exchangeFunction.exchange(isA(ClientRequest.class)))
                .thenReturn(Mono.error(new ConnectException("refused")));
        StepVerifier.create(peerClient.getTip()).expectComplete().verify(WAIT);
    }

    @Test
    void getTipInvalid() {
        respond(HttpStatus.OK, "{\"blocks\":[{\"timestamp\":{\"to\":\"invalid\"}}]}");
        StepVerifier.create(peerClient.getTip()).expectComplete().verify(WAIT);
    }

    @Test
    void getTipServerError() {
        respond(HttpStatus.INTERNAL_SERVER_ERROR, "{}");
        StepVerifier.create(peerClient.getTip()).expectComplete().verify(WAIT);
    }

    @Test
    void getTipTimeout() {
        when(exchangeFunction.exchange(isA(ClientRequest.class))).thenReturn(Mono.never());
        StepVerifier.create(peerClient.getTip()).expectComplete().verify(WAIT);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            200, UP,      true
            200, UNKNOWN, true
            204, UP,      false
            404, UP,      false
            503, DOWN,    false
            """)
    void isUp(final int httpStatus, final String status, final boolean expected) {
        respond(HttpStatus.valueOf(httpStatus), "{\"status\":\"%s\"}".formatted(status));

        StepVerifier.create(peerClient.isUp())
                .expectNext(expected)
                .expectComplete()
                .verify(WAIT);

        final var request = ArgumentCaptor.forClass(ClientRequest.class);
        verify(exchangeFunction).exchange(request.capture());
        assertThat(request.getValue().url()).isEqualTo(URI.create("http://peer:8080/actuator/health/peer"));
    }

    @Test
    void isUpError() {
        when(exchangeFunction.exchange(isA(ClientRequest.class)))
                .thenReturn(Mono.error(new ConnectException("refused")));
        StepVerifier.create(peerClient.isUp())
                .expectNext(false)
                .expectComplete()
                .verify(WAIT);
    }

    @Test
    void isUpTimeout() {
        when(exchangeFunction.exchange(isA(ClientRequest.class))).thenReturn(Mono.never());
        StepVerifier.create(peerClient.isUp())
                .expectNext(false)
                .expectComplete()
                .verify(WAIT);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            1700000000.123456789, 1700000000, 123456789
            1700000000.000000000, 1700000000, 0
            1700000000,           1700000000, 0
            1700000000.5,         1700000000, 500000000
            """)
    void parseTip(final String to, final long seconds, final long nanos) {
        final var response = new BlocksResponse()
                .blocks(new ArrayList<>(List.of(new Block().timestamp(new TimestampRange().to(to)))));
        assertThat(PeerClient.parseTip(response)).isEqualTo(Instant.ofEpochSecond(seconds, nanos));
    }

    @Test
    void parseTipMissing() {
        assertThat(PeerClient.parseTip(new BlocksResponse())).isNull();
        assertThat(PeerClient.parseTip(new BlocksResponse().blocks(new ArrayList<>())))
                .isNull();
        assertThat(PeerClient.parseTip(new BlocksResponse().blocks(new ArrayList<>(List.of(new Block())))))
                .isNull();
        assertThat(PeerClient.parseTip(new BlocksResponse()
                        .blocks(new ArrayList<>(List.of(new Block().timestamp(new TimestampRange()))))))
                .isNull();
    }

    private void respond(final HttpStatus status, final String body) {
        when(exchangeFunction.exchange(isA(ClientRequest.class)))
                .thenReturn(Mono.just(ClientResponse.create(status)
                        .header("Content-Type", "application/json")
                        .body(body)
                        .build()));
    }
}

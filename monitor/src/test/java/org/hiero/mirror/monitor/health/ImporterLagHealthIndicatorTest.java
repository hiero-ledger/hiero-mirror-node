// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.monitor.subscribe.rest.RestApiClient;
import org.hiero.mirror.rest.model.Block;
import org.hiero.mirror.rest.model.BlocksResponse;
import org.hiero.mirror.rest.model.TimestampRange;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

@ExtendWith(OutputCaptureExtension.class)
class ImporterLagHealthIndicatorTest {

    private static final Instant NOW = Instant.ofEpochSecond(1_700_000_000L);
    private static final Duration THRESHOLD = Duration.ofSeconds(20);

    private ExchangeFunction exchangeFunction;
    private ImporterLagHealthProperties properties;
    private RestApiClient restApiClient;

    @BeforeEach
    void setup() {
        exchangeFunction = mock(ExchangeFunction.class);
        properties = new ImporterLagHealthProperties();
        properties.setPeerBaseUrl("http://peer");
        properties.setTimeout(Duration.ofMillis(500));
        restApiClient = mock(RestApiClient.class);
    }

    @ParameterizedTest(name = "local age {0}, peer age {1} -> {2}")
    @CsvSource(textBlock = """
            5,    ,     UNKNOWN
            30,   ,     UNKNOWN
                , ,     UNKNOWN
                , 5,    DOWN
                , 3600, DOWN
            5,    0,    UP
            25,   5,    UP
            26,   5,    DOWN
            45,   5,    DOWN
            30,   40,   UP
            3600, 3590, UP
            3600, 3570, DOWN
            """)
    void evaluate(@Nullable final Integer localAge, @Nullable final Integer peerAge, final String expected) {
        final var health = ImporterLagHealthIndicator.evaluate(tip(localAge), tip(peerAge), THRESHOLD);

        assertThat(health.getStatus()).isEqualTo(new Status(expected));
    }

    @Test
    void evaluateDetails() {
        final var health = ImporterLagHealthIndicator.evaluate(tip(30), tip(5), THRESHOLD);

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails())
                .containsExactly(
                        entry("reason", "Local tip is behind the peer"),
                        entry("behind", "25.000s"),
                        entry("localTip", tip(30).toString()),
                        entry("peerTip", tip(5).toString()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            30, 5,  25.000s
            5,  30, -25.000s
            10, 10, 0.000s
            """)
    void evaluateBehind(final int localAge, final int peerAge, final String expected) {
        final var health = ImporterLagHealthIndicator.evaluate(tip(localAge), tip(peerAge), THRESHOLD);
        assertThat(health.getDetails()).containsEntry("behind", expected);
    }

    @Test
    void evaluateBehindMissingTip() {
        assertThat(ImporterLagHealthIndicator.evaluate(null, tip(5), THRESHOLD).getDetails())
                .doesNotContainKey("behind");
        assertThat(ImporterLagHealthIndicator.evaluate(tip(5), null, THRESHOLD).getDetails())
                .doesNotContainKey("behind");
    }

    @Test
    void upWhenDisabled() {
        properties.setEnabled(false);
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        verifyNoInteractions(restApiClient, exchangeFunction);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void upWhenNoPeerBaseUrl(final String peerBaseUrl) {
        properties.setPeerBaseUrl(peerBaseUrl);
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        verifyNoInteractions(restApiClient, exchangeFunction);
    }

    @Test
    void unknownBeforeFirstPoll() {
        assertThat(indicator().health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void pollFresh() {
        localTipAgo(Duration.ofSeconds(2));
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void pollBehindHealthyPeer() {
        localTipAgo(Duration.ofSeconds(60));
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.health().getDetails()).containsKeys("localTip", "peerTip");
    }

    @Test
    void pollLocalError() {
        when(restApiClient.getLatestBlock()).thenReturn(Mono.error(new ConnectException("refused")));
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void pollLocalTimeout() {
        when(restApiClient.getLatestBlock()).thenReturn(Mono.never());
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void pollPeerDown() {
        localTipAgo(Duration.ofSeconds(60));
        peer(HttpStatus.SERVICE_UNAVAILABLE, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void pollPeerUnreachable() {
        localTipAgo(Duration.ofSeconds(60));
        when(exchangeFunction.exchange(isA(ClientRequest.class)))
                .thenReturn(Mono.error(new ConnectException("refused")));
        final var indicator = indicator();

        indicator.poll();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void pollLogsEveryDownAndRecovery(final CapturedOutput output) {
        localTipAgo(Duration.ofSeconds(60));
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();
        indicator.poll();
        localTipAgo(Duration.ofSeconds(2));
        indicator.poll();
        indicator.poll();

        final var logs = output.getAll();
        assertThat(StringUtils.countMatches(logs, "Importer lag status is DOWN"))
                .isEqualTo(2);
        assertThat(logs).containsOnlyOnce("Importer lag status changed from DOWN to UP");
    }

    @Test
    void pollLogsUpAndUnknownOnlyOnStatusChange(final CapturedOutput output) {
        localTipAgo(Duration.ofSeconds(2));
        peer(HttpStatus.OK, Duration.ofSeconds(2));
        final var indicator = indicator();

        indicator.poll();
        indicator.poll();
        peer(HttpStatus.SERVICE_UNAVAILABLE, Duration.ofSeconds(2));
        indicator.poll();
        indicator.poll();
        when(restApiClient.getLatestBlock()).thenThrow(new IllegalStateException("failed"));
        indicator.poll();

        assertThat(indicator.health().getDetails()).containsEntry("reason", "Lag check failed: failed");
        assertThat(output.getAll())
                .containsOnlyOnce("Importer lag status changed from UNKNOWN to UP")
                .containsOnlyOnce("Importer lag status changed from UP to UNKNOWN")
                .doesNotContain("Lag check failed")
                .doesNotContain("Importer lag status is DOWN");
    }

    private ImporterLagHealthIndicator indicator() {
        final var builder = WebClient.builder().exchangeFunction(exchangeFunction);
        return new ImporterLagHealthIndicator(properties, restApiClient, builder);
    }

    private void localTipAgo(final Duration age) {
        when(restApiClient.getLatestBlock())
                .thenReturn(Mono.just(blocks(Instant.now().minus(age))));
    }

    private void peer(final HttpStatus healthStatus, final Duration tipAge) {
        when(exchangeFunction.exchange(isA(ClientRequest.class))).thenAnswer(invocation -> {
            final ClientRequest request = invocation.getArgument(0);
            if (request.url().getPath().equals(PeerClient.HEALTH_PATH)) {
                return Mono.just(json(healthStatus, "{}"));
            }

            final var to = Instant.now().minus(tipAge);
            final var body = "{\"blocks\":[{\"timestamp\":{\"from\":\"%d.000000000\",\"to\":\"%d.%09d\"}}]}"
                    .formatted(to.getEpochSecond(), to.getEpochSecond(), to.getNano());
            return Mono.just(json(HttpStatus.OK, body));
        });
    }

    private static BlocksResponse blocks(final Instant to) {
        final var timestamp = new TimestampRange().to("%d.%09d".formatted(to.getEpochSecond(), to.getNano()));
        return new BlocksResponse().blocks(new ArrayList<>(List.of(new Block().timestamp(timestamp))));
    }

    private static ClientResponse json(final HttpStatus status, final String body) {
        return ClientResponse.create(status)
                .header("Content-Type", "application/json")
                .body(body)
                .build();
    }

    private static @Nullable Instant tip(@Nullable final Integer ageSeconds) {
        return ageSeconds != null ? NOW.minusSeconds(ageSeconds) : null;
    }
}

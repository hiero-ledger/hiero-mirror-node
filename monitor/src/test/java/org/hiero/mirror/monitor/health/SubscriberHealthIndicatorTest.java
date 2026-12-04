// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import lombok.Getter;
import lombok.SneakyThrows;
import org.hiero.mirror.monitor.publish.PublishScenario;
import org.hiero.mirror.monitor.publish.PublishScenarioProperties;
import org.hiero.mirror.monitor.publish.generator.TransactionGenerator;
import org.hiero.mirror.monitor.subscribe.MirrorSubscriber;
import org.hiero.mirror.monitor.subscribe.Scenario;
import org.hiero.mirror.monitor.subscribe.TestScenario;
import org.hiero.mirror.monitor.subscribe.rest.RestApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
@MockitoSettings(strictness = Strictness.LENIENT)
class SubscriberHealthIndicatorTest {

    @Mock
    private MirrorSubscriber mirrorSubscriber;

    @Mock
    private RestApiClient restApiClient;

    @Mock
    private TransactionGenerator transactionGenerator;

    @Mock
    private ReleaseHealthProperties releaseHealthProperties;

    @Mock
    private SubscriberHealthProperties subscriberHealthProperties;

    @Mock
    private MeterRegistry meterRegistry;

    @InjectMocks
    private SubscriberHealthIndicator subscriberHealthIndicator;

    @BeforeEach
    void setUp() {
        when(subscriberHealthProperties.isEnabled()).thenReturn(true);
    }

    @Test
    void enabledDefaultsToTrue() {
        assertThat(new SubscriberHealthProperties().isEnabled()).isTrue();
    }

    @Test
    void disabled(CapturedOutput output) {
        when(subscriberHealthProperties.isEnabled()).thenReturn(false);

        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.UP);
        verifyNoInteractions(restApiClient, mirrorSubscriber, transactionGenerator);
        assertThat(output).asString().doesNotContain("Subscriber status");
    }

    @Test
    void logsStatus(CapturedOutput output) {
        when(releaseHealthProperties.isFailWhenInactive()).thenReturn(true);
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(0.0)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(1.0)));
        when(restApiClient.getTransactionsStatusCode()).thenReturn(Mono.just(HttpStatusCode.valueOf(200)));

        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(output)
                .asString()
                .containsOnlyOnce("Subscriber status is DOWN due to Publishing or subscribing is inactive");
    }

    @ParameterizedTest
    @CsvSource({
        "1.0, 1.0, 200, UP, false", // healthy
        "0.0, 1.0, 200, UNKNOWN, false", // publishing inactive
        "1.0, 0.0, 200, UNKNOWN, false", // subscribing inactive
        "0.0, 0.0, 200, UNKNOWN, false", // publishing and subscribing inactive
        "1.0, 1.0, 400, UNKNOWN, false", // unknown transactions status
        "1.0, 1.0, 500, DOWN, false", // transactions down
        "0.0, 0.0, 500, DOWN, false", // publishing and subscribing inactive and transactions down
        "0.0, 1.0, 500, DOWN, false", // transactions down and publishing inactive
        "1.0, 0.0, 500, DOWN, false", // transactions down and subscribing inactive
        "1.0, 1.0, 200, UP, true", // healthy
        "0.0, 1.0, 500, DOWN, true", // publishing inactive
        "1.0, 0.0, 500, DOWN, true", // subscribing inactive
        "0.0, 0.0, 500, DOWN, true", // publishing and subscribing inactive
        "1.0, 1.0, 400, UNKNOWN, true", // unknown transactions status
        "1.0, 1.0, 500, DOWN, true", // transactions down
        "0.0, 0.0, 500, DOWN, true", // publishing and subscribing inactive and transactions down
        "0.0, 1.0, 500, DOWN, true", // transactions down and publishing inactive
        "1.0, 0.0, 500, DOWN, true", // transactions down and subscribing inactive
    })
    void health(
            double publishRate,
            double subscribeRate,
            int transactionsStatusCode,
            Status status,
            boolean failWhenInactive) {
        when(releaseHealthProperties.isFailWhenInactive()).thenReturn(failWhenInactive);
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(publishRate)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(subscribeRate)));
        when(restApiClient.getTransactionsStatusCode())
                .thenReturn(Mono.just(HttpStatusCode.valueOf(transactionsStatusCode)));
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(status);
    }

    @SneakyThrows
    @Test
    void restTransactionsConnectException() {
        var exception = new WebClientRequestException(
                new ConnectException("Connection refused"),
                HttpMethod.GET,
                new URI("http://localhost/api/v1/transactions"),
                HttpHeaders.EMPTY);
        when(restApiClient.getTransactionsStatusCode()).thenReturn(Mono.error(exception));
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
    }

    @SneakyThrows
    @Test
    void restTransactionsTimeoutException() {
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(1.0)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(1.0)));
        when(restApiClient.getTransactionsStatusCode())
                .thenReturn(Mono.delay(Duration.ofSeconds(6L)).thenReturn(HttpStatusCode.valueOf(200)));

        StepVerifier.withVirtualTime(() -> subscriberHealthIndicator.health())
                .thenAwait(Duration.ofSeconds(10L))
                .expectNextMatches(s -> s.getStatus() == Status.DOWN
                        && ((String) s.getDetails().get("reason")).contains("within 5000ms"))
                .expectComplete()
                .verify(Duration.ofSeconds(1L));
    }

    @Test
    void restTransactionsError() {
        when(restApiClient.getTransactionsStatusCode()).thenReturn(Mono.error(new RuntimeException("Test exception")));
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.UNKNOWN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoveryHysteresisHoldsDownUntilThresholdMet() {
        when(subscriberHealthProperties.getRecoveryThreshold()).thenReturn(2);
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(1.0)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(1.0)));
        when(restApiClient.getTransactionsStatusCode())
                .thenReturn(
                        Mono.just(HttpStatusCode.valueOf(500)),
                        Mono.just(HttpStatusCode.valueOf(200)),
                        Mono.just(HttpStatusCode.valueOf(200)));

        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.UP);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoveryHysteresisResetsOnRepeatedDown() {
        when(subscriberHealthProperties.getRecoveryThreshold()).thenReturn(2);
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(1.0)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(1.0)));
        when(restApiClient.getTransactionsStatusCode())
                .thenReturn(
                        Mono.just(HttpStatusCode.valueOf(500)),
                        Mono.just(HttpStatusCode.valueOf(200)),
                        Mono.just(HttpStatusCode.valueOf(500)),
                        Mono.just(HttpStatusCode.valueOf(200)),
                        Mono.just(HttpStatusCode.valueOf(200)));

        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.UP);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoveryHysteresisUnknownDoesNotCountAsRecovery() {
        when(subscriberHealthProperties.getRecoveryThreshold()).thenReturn(2);
        when(transactionGenerator.scenarios()).thenReturn(Flux.just(publishScenario(1.0)));
        when(mirrorSubscriber.getSubscriptions()).thenReturn(Flux.just(subscribeScenario(1.0)));
        when(restApiClient.getTransactionsStatusCode())
                .thenReturn(
                        Mono.just(HttpStatusCode.valueOf(500)),
                        Mono.just(HttpStatusCode.valueOf(400)),
                        Mono.just(HttpStatusCode.valueOf(200)),
                        Mono.just(HttpStatusCode.valueOf(200)));

        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        // an UNKNOWN result while recovering isn't confirmation of health, so it must not advance the count
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.DOWN);
        assertThat(subscriberHealthIndicator.health().block())
                .extracting(Health::getStatus)
                .isEqualTo(Status.UP);
    }

    private PublishScenario publishScenario(double rate) {
        return new TestPublishScenario(rate);
    }

    private Scenario<?, ?> subscribeScenario(double rate) {
        TestScenario testScenario = new TestScenario();
        testScenario.setRate(rate);
        return testScenario;
    }

    @Getter
    private static class TestPublishScenario extends PublishScenario {

        private final double rate;

        private TestPublishScenario(double rate) {
            super(new PublishScenarioProperties());
            this.rate = rate;
        }
    }
}

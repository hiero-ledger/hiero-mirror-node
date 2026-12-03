// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

class ImporterLagHealthIndicatorTest {
    private static final String THIS_CLUSTER = "mainnet-1";
    private static final String OTHER_CLUSTER = "mainnet-2";

    @Test
    void upWhenDisabled() {
        final var props = props(p -> p.setEnabled(false));
        final var client = mock(PrometheusApiClient.class);
        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        verifyNoInteractions(client);
    }

    @Test
    void upWhenLocalClusterMissing() {
        final var props = props(p -> p.setLocalCluster(null));
        final var client = mock(PrometheusApiClient.class);
        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        verifyNoInteractions(client);
    }

    @Test
    void upWhenAlternateClusterMissing() {
        final var props = props(p -> p.setClusters(Collections.emptyList()));
        final var client = mock(PrometheusApiClient.class);
        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        verifyNoInteractions(client);
    }

    @Test
    void cacheExpiryDefaultsToThirtySeconds() {
        assertThat(new ImporterLagHealthProperties().getCacheExpiry()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void cacheHit() {
        final var clock = new MutableClock(Instant.EPOCH);
        final var props = props(p -> p.setCacheExpiry(Duration.ofSeconds(30)));
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(series(THIS_CLUSTER, props.getThresholdSeconds() - 1))))
                .thenReturn(success(List.of(
                        series(THIS_CLUSTER, props.getThresholdSeconds() * 2),
                        series(OTHER_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);
        indicator.setClock(clock);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        clock.advance(Duration.ofSeconds(29));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        verify(client, times(1)).query(anyString());
    }

    @Test
    void cacheExpired() {
        final var clock = new MutableClock(Instant.EPOCH);
        final var props = props(p -> p.setCacheExpiry(Duration.ofSeconds(30)));
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(series(THIS_CLUSTER, props.getThresholdSeconds() - 1))))
                .thenReturn(success(List.of(
                        series(THIS_CLUSTER, props.getThresholdSeconds() * 2),
                        series(OTHER_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);
        indicator.setClock(clock);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        clock.advance(props.getCacheExpiry());
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        verify(client, times(2)).query(anyString());
    }

    @Test
    void cachesFailedQueryUntilExpiry() {
        final var clock = new MutableClock(Instant.EPOCH);
        final var props = props(p -> p.setCacheExpiry(Duration.ofSeconds(10)));
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString())).thenThrow(new RuntimeException("boom"));

        final var indicator = new ImporterLagHealthIndicator(props, client);
        indicator.setClock(clock);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
        verify(client, times(1)).query(anyString());

        clock.advance(props.getCacheExpiry());
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
        verify(client, times(2)).query(anyString());
    }

    @Test
    void unknownOnClientError() {
        final var props = props(p -> {});
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString())).thenThrow(new RuntimeException("boom"));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        verify(client).query(anyString());
    }

    @Test
    void upWhenLocalBelowThreshold() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(
                        series(THIS_CLUSTER, props.getThresholdSeconds() - 1),
                        series(OTHER_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void upWhenLocalNotInPrometheusResult() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(series(OTHER_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void downWhenLocalAboveThresholdAndOtherClearlyBetter() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(
                        series(THIS_CLUSTER, props.getThresholdSeconds() * 2),
                        series(OTHER_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void upWhenLocalAboveThresholdButOtherNotBetterEnough() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(
                        series(THIS_CLUSTER, props.getThresholdSeconds() + 1),
                        series(OTHER_CLUSTER, props.getThresholdSeconds()))));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void unknownWhenLocalAboveThresholdButNoPeerData() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(series(THIS_CLUSTER, props.getThresholdSeconds() * 2))));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void queriesPrometheusWithExpectedMetricName() {
        final var props = props(p -> p.setLocalCluster(THIS_CLUSTER));
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString()))
                .thenReturn(success(List.of(series(THIS_CLUSTER, props.getThresholdSeconds() - 1))));

        final var indicator = new ImporterLagHealthIndicator(props, client);
        indicator.health();

        verify(client)
                .query(argThat(q -> q.contains("hiero_mirror_importer_stream_latency_seconds_sum")
                        && q.contains("hiero_mirror_monitor_health")));
    }

    @Test
    void unknownWhenResultSeriesEmpty() {
        final var props = props(p -> {});
        final var client = mock(PrometheusApiClient.class);

        when(client.query(anyString())).thenReturn(success(List.of()));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health).isNotNull();
        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void upWhenAllSeriesAreInvalid() {
        final var props = props(p -> {});
        final var client = mock(PrometheusApiClient.class);

        final var invalid = Arrays.asList(
                (PrometheusApiClient.PrometheusSeries) null,
                new PrometheusApiClient.PrometheusSeries(new PrometheusApiClient.PrometheusMetric(THIS_CLUSTER), null),
                new PrometheusApiClient.PrometheusSeries(null, List.of(1.0d, "5.0")),
                new PrometheusApiClient.PrometheusSeries(
                        new PrometheusApiClient.PrometheusMetric(THIS_CLUSTER), List.of("only-one")));

        when(client.query(anyString())).thenReturn(success(invalid));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health).isNotNull();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void upWhenSeriesClusterMissingOrBlank() {
        final var props = props(p -> {});
        final var client = mock(PrometheusApiClient.class);

        final var missingCluster =
                List.of(series(null, props.getThresholdSeconds() * 2), series("   ", props.getThresholdSeconds() - 1));

        when(client.query(anyString())).thenReturn(success(missingCluster));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health).isNotNull();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void unknownWhenOtherClusterLagIsNotANumber() {
        final var props = props(p -> {
            p.setLocalCluster(THIS_CLUSTER);
        });

        final var client = mock(PrometheusApiClient.class);

        final var local = series(THIS_CLUSTER, props.getThresholdSeconds() * 2);
        final var otherBad = rawSeries(THIS_CLUSTER, "not-a-number");

        when(client.query(anyString())).thenReturn(success(List.of(local, otherBad)));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        // the only peer series present fails to parse, leaving no usable peer data to compare against
        assertThat(health).isNotNull();
        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void unknownWhenPrometheusStatusNotSuccess() {
        final var props = props(p -> {});
        final var client = mock(PrometheusApiClient.class);
        when(client.query(anyString())).thenReturn(new PrometheusApiClient.PrometheusQueryResponse("error", null));

        final var indicator = new ImporterLagHealthIndicator(props, client);

        final var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
    }

    private static ImporterLagHealthProperties props(final Consumer<ImporterLagHealthProperties> customize) {
        final var p = new ImporterLagHealthProperties();
        p.setEnabled(true);
        p.setPrometheusBaseUrl("https://prometheus.example/api/prom");
        p.setTimeout(Duration.ofSeconds(1));
        p.setLocalCluster(THIS_CLUSTER);
        p.setClusters(List.of(OTHER_CLUSTER));
        p.setThresholdSeconds(10);
        customize.accept(p);
        return p;
    }

    private static PrometheusApiClient.PrometheusQueryResponse success(
            final List<PrometheusApiClient.PrometheusSeries> result) {
        final var data = new PrometheusApiClient.PrometheusData("vector", result);
        return new PrometheusApiClient.PrometheusQueryResponse("success", data);
    }

    private static PrometheusApiClient.PrometheusSeries series(final String cluster, final double value) {
        final var metric = new PrometheusApiClient.PrometheusMetric(cluster);
        final var sample = List.<Object>of(1.0d, Double.toString(value));
        return new PrometheusApiClient.PrometheusSeries(metric, sample);
    }

    private static PrometheusApiClient.PrometheusSeries rawSeries(final String cluster, final String value) {
        final var metric = new PrometheusApiClient.PrometheusMetric(cluster);
        final var sample = List.<Object>of(1.0d, value);
        return new PrometheusApiClient.PrometheusSeries(metric, sample);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(final Instant instant) {
            this.instant = instant;
        }

        private void advance(final Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}

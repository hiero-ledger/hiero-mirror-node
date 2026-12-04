// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import com.google.common.base.Suppliers;
import jakarta.inject.Named;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

@CustomLog
@Named
@RequiredArgsConstructor
final class ImporterLagHealthIndicator implements HealthIndicator {

    private static final String PROMETHEUS_LAG_QUERY = """
      max by (cluster) (
        sum(rate(hiero_mirror_importer_stream_latency_seconds_sum
            {application="importer",type!="BALANCE",cluster=~"%1$s"}[3m]))
        by (cluster, namespace)
        /
        sum(rate(hiero_mirror_importer_stream_latency_seconds_count
            {application="importer",type!="BALANCE",cluster=~"%1$s"}[3m]))
        by (cluster, namespace)
      )
      and on (cluster)
      (
        sum by (cluster) (
          max by (cluster, type) (
            hiero_mirror_monitor_health{application="monitor",cluster=~"%1$s"}
          )
        ) >= 2
      )
      """;

    private final ImporterLagHealthProperties properties;
    private final PrometheusApiClient prometheusClient;

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    private final Supplier<Health> cachedHealth =
            Suppliers.memoizeWithExpiration(this::queryHealth, properties.getCacheExpiry());

    @Override
    public Health health() {
        return properties.isEnabled() ? getCachedHealth().get() : up();
    }

    private Health queryHealth() {
        try {
            return evaluate(prometheusClient.query(buildLagQuery()));
        } catch (final Exception e) {
            log.warn("Lag status is unknown because the health check failed: {}", e.getMessage());
            return unknown();
        }
    }

    private String buildLagQuery() {
        return PROMETHEUS_LAG_QUERY.formatted(properties.getClusterRegex());
    }

    private Health evaluate(final PrometheusApiClient.PrometheusQueryResponse resp) {
        final var localCluster = properties.getLocalCluster();

        if (resp == null || resp.getSeries().isEmpty()) {
            log.info("Lag status is unknown due to no data available");
            return unknown();
        }

        final var lagByCluster = parseLagByCluster(resp.getSeries());
        final var localLag = lagByCluster.get(localCluster);

        if (!isLagAboveThreshold(localLag)) {
            logUp(localLag);
            return up();
        }

        lagByCluster.remove(localCluster);
        final var bestOther = bestOtherLag(lagByCluster);

        if (bestOther.isEmpty()) {
            log.info("Lag status is unknown with a lag of {} seconds due to no peer data to compare against", localLag);
            return unknown();
        }

        final var behindPeers = isOtherClearlyBetter(bestOther.getAsDouble(), localLag);
        log.info(
                "Lag status is {} with a lag of {} seconds and a best peer lag of {} seconds",
                behindPeers ? "down" : "up",
                localLag,
                bestOther.getAsDouble());
        return behindPeers ? down() : up();
    }

    private void logUp(final Double localLag) {
        if (localLag == null) {
            log.info("Lag status is up");
            return;
        }
        log.info("Lag status is up with a lag of {} seconds", localLag);
    }

    private boolean isLagAboveThreshold(final Double lagSeconds) {
        return lagSeconds != null && Double.isFinite(lagSeconds) && lagSeconds > properties.getThresholdSeconds();
    }

    private OptionalDouble bestOtherLag(final Map<String, Double> lagByCluster) {
        return lagByCluster.values().stream()
                .filter(Objects::nonNull)
                .filter(Double::isFinite)
                .mapToDouble(Double::doubleValue)
                .min();
    }

    private boolean isOtherClearlyBetter(final double bestOtherLag, final double localLag) {
        final var margin = properties.getThresholdSeconds();
        return (bestOtherLag + margin) < localLag;
    }

    private Map<String, Double> parseLagByCluster(final List<PrometheusApiClient.PrometheusSeries> series) {
        return series.stream()
                .filter(Objects::nonNull)
                .map(this::toClusterLagEntry)
                .flatMap(Optional::stream)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (_, b) -> b, HashMap::new));
    }

    private Optional<Map.Entry<String, Double>> toClusterLagEntry(final PrometheusApiClient.PrometheusSeries s) {
        final var metric = s.metric();
        final var value = s.value();

        if (metric == null || value == null || value.size() < 2) {
            return Optional.empty();
        }

        final var cluster = StringUtils.trimToNull(metric.cluster());
        if (cluster == null) {
            return Optional.empty();
        }

        final var raw = value.get(1);
        return parseDouble(raw).map(lagSeconds -> Map.entry(cluster, lagSeconds));
    }

    private Optional<Double> parseDouble(final Object raw) {
        try {
            return Optional.of(Double.parseDouble(String.valueOf(raw)));
        } catch (final NumberFormatException _) {
            log.warn("Error parsing raw value {}", raw);
            return Optional.empty();
        }
    }

    private static Health up() {
        return Health.up().build();
    }

    private static Health down() {
        return Health.down().build();
    }

    private static Health unknown() {
        return Health.unknown().build();
    }
}

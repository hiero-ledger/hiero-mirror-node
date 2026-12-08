// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.health;

import com.google.common.io.BaseEncoding;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Named;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.hiero.mirror.monitor.publish.generator.TransactionGenerator;
import org.hiero.mirror.monitor.subscribe.MirrorSubscriber;
import org.hiero.mirror.monitor.subscribe.Scenario;
import org.hiero.mirror.monitor.subscribe.rest.RestApiClient;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import reactor.core.publisher.Mono;

@CustomLog
@Named
@RequiredArgsConstructor
public final class SubscriberHealthIndicator implements ReactiveHealthIndicator {
    private static final String METRIC_NAME = "hiero.mirror.monitor.health";
    private static final AtomicInteger CLUSTER_UP = new AtomicInteger(0);

    private static final String INACTIVE_REASON = "Publishing or subscribing is inactive";
    private static final Mono<Health> UNKNOWN = health(Status.UNKNOWN, INACTIVE_REASON);
    private static final Mono<Health> UP = health(Status.UP, "");
    private static final Mono<Health> DOWN = health(Status.DOWN, INACTIVE_REASON);

    // 25 bytes encode to 40 base32 characters, the shortest alias the REST Java API accepts
    private static final int ALIAS_BYTES = 25;
    private static final BaseEncoding BASE32 = BaseEncoding.base32().omitPadding();
    private static final Duration REST_TIMEOUT = Duration.ofSeconds(5);

    // An alias no account has, generated once per start, so looking it up queries every shard without matching a row
    private final String alias = randomAlias();

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    private final Mono<Health> cachedHealth = createCachedHealth();

    private final Object hysteresisLock = new Object();
    private volatile Health lastLoggedHealth;
    private Status lastReportedStatus = Status.UP;
    private int consecutiveUp = 0;

    private final ReleaseHealthProperties releaseHealthProperties;
    private final SubscriberHealthProperties subscriberHealthProperties;
    private final MirrorSubscriber mirrorSubscriber;
    private final RestApiClient restApiClient;
    private final TransactionGenerator transactionGenerator;
    private final MeterRegistry meterRegistry;

    @PostConstruct
    private void registerGauge() {
        Gauge.builder(METRIC_NAME, CLUSTER_UP, AtomicInteger::get)
                .tag("type", "cluster")
                .register(meterRegistry);
    }

    private static Health status(Status status, String reason) {
        final var health = Health.status(status);
        if (StringUtils.isNotBlank(reason)) {
            health.withDetail("reason", reason);
        }
        return health.build();
    }

    private static Mono<Health> health(Status status, String reason) {
        return Mono.just(status(status, reason));
    }

    @Override
    public Mono<Health> health() {
        final var health = subscriberHealthProperties.isEnabled() ? getCachedHealth() : UP;
        return health.doOnNext(this::recordHealthMetric);
    }

    // Probes that arrive within the cache expiry share one evaluation, so a burst of probes sends one round of REST
    // requests and advances the recovery hysteresis once
    private Mono<Health> createCachedHealth() {
        final var health = Mono.defer(this::getHealth);
        final var cacheExpiry = subscriberHealthProperties.getCacheExpiry();
        return cacheExpiry.isZero() ? health : health.cache(cacheExpiry);
    }

    private Mono<Health> getHealth() {
        return restHealth()
                .flatMap(health ->
                        health.getStatus() == Status.UP ? publishing().switchIfEmpty(subscribing()) : Mono.just(health))
                .map(this::applyRecoveryHysteresis)
                .doOnNext(this::logStatus);
    }

    // Report DOWN immediately, but require recoveryThreshold consecutive genuinely UP results before
    // clearing it, so a sustained outage isn't masked by one lucky healthy poll - or by an ambiguous
    // UNKNOWN result, which isn't confirmation of recovery - in between.
    private Health applyRecoveryHysteresis(Health computed) {
        final var awaitingRecovery = status(
                Status.DOWN,
                "Awaiting %d consecutive healthy checks to recover"
                        .formatted(subscriberHealthProperties.getRecoveryThreshold()));

        synchronized (hysteresisLock) {
            if (computed.getStatus() == Status.DOWN) {
                consecutiveUp = 0;
                lastReportedStatus = Status.DOWN;
                return computed;
            }

            if (lastReportedStatus != Status.DOWN) {
                lastReportedStatus = computed.getStatus();
                return computed;
            }

            if (computed.getStatus() != Status.UP) {
                consecutiveUp = 0;
                return awaitingRecovery;
            }

            if (++consecutiveUp < subscriberHealthProperties.getRecoveryThreshold()) {
                return awaitingRecovery;
            }

            consecutiveUp = 0;
            lastReportedStatus = Status.UP;
            return computed;
        }
    }

    private void logStatus(Health health) {
        if (health.equals(lastLoggedHealth)) {
            return;
        }

        synchronized (hysteresisLock) {
            if (health.equals(lastLoggedHealth)) {
                return;
            }
            lastLoggedHealth = health;
            final var reason = health.getDetails().get("reason");
            if (reason instanceof String text && StringUtils.isNotBlank(text)) {
                log.info("Subscriber status is {} due to {}", health.getStatus(), text);
            } else {
                log.info("Subscriber status is {}", health.getStatus());
            }
        }
    }

    private void recordHealthMetric(Health health) {
        final var status = health != null ? health.getStatus() : Status.UP;
        CLUSTER_UP.set(Status.UP.equals(status) ? 1 : 0);
    }

    // Returns down or unknown if all publish scenarios aggregated rate has dropped to zero, otherwise returns an empty
    // flux
    private Mono<Health> publishing() {
        return transactionGenerator
                .scenarios()
                .map(Scenario::getRate)
                .reduce(0.0, Double::sum)
                .filter(sum -> sum <= 0)
                .flatMap(n -> getHealthForZeroRate());
    }

    // Returns up if any subscription is running and its rate is above zero, otherwise returns down or unknown
    private Mono<Health> subscribing() {
        return mirrorSubscriber
                .getSubscriptions()
                .map(Scenario::getRate)
                .reduce(0.0, Double::sum)
                .filter(sum -> sum > 0)
                .flatMap(n -> UP)
                .switchIfEmpty(getHealthForZeroRate());
    }

    // Checks the REST API without querying the database, and the database on every shard through the REST Java API
    private Mono<Health> restHealth() {
        final var liveness =
                statusHealth("REST liveness", restApiClient.getLivenessStatusCode(), HttpStatusCode::is2xxSuccessful);
        final var aliasLookup = statusHealth(
                "REST Java alias lookup",
                restApiClient.getAirdropsStatusCode(alias),
                // The alias matches no account, so a 404 means every shard answered
                code -> code.is2xxSuccessful() || code.isSameCodeAs(HttpStatus.NOT_FOUND));
        return Mono.zip(liveness, aliasLookup, SubscriberHealthIndicator::worse);
    }

    private Mono<Health> statusHealth(
            final String name, final Mono<HttpStatusCode> response, final Predicate<HttpStatusCode> healthy) {
        return response.flatMap(statusCode -> {
                    if (healthy.test(statusCode)) {
                        return UP;
                    }

                    final var status = statusCode.is5xxServerError() ? Status.DOWN : Status.UNKNOWN;
                    final var statusMessage =
                            "%s status is %s with status code %s".formatted(name, status, statusCode.value());
                    log.error(statusMessage);
                    return health(status, statusMessage);
                })
                .timeout(REST_TIMEOUT)
                .onErrorResume(e -> {
                    var status = Status.UNKNOWN;
                    // Connection issue can be caused by database being down, since the rest API service will become
                    // unavailable eventually
                    final var rootCause = ExceptionUtils.getRootCause(e);
                    if (rootCause instanceof ConnectException
                            || rootCause instanceof TimeoutException
                            || rootCause instanceof UnknownHostException) {
                        status = Status.DOWN;
                    }

                    final var statusMessage = "%s status is %s with error: %s".formatted(name, status, e.getMessage());
                    log.error(statusMessage);
                    return health(status, statusMessage);
                });
    }

    private Mono<Health> getHealthForZeroRate() {
        return releaseHealthProperties.isFailWhenInactive() ? DOWN : UNKNOWN;
    }

    private static String randomAlias() {
        final var bytes = new byte[ALIAS_BYTES];
        new SecureRandom().nextBytes(bytes);
        return BASE32.encode(bytes);
    }

    // DOWN outranks UNKNOWN, which outranks UP
    private static Health worse(final Health first, final Health second) {
        return first.getStatus() == Status.DOWN || second.getStatus() == Status.UP ? first : second;
    }
}

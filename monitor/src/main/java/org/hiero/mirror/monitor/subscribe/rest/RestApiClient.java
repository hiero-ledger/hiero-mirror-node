// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.monitor.subscribe.rest;

import jakarta.inject.Named;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import lombok.CustomLog;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.hiero.mirror.monitor.MonitorProperties;
import org.hiero.mirror.rest.model.BlocksResponse;
import org.hiero.mirror.rest.model.NetworkNode;
import org.hiero.mirror.rest.model.NetworkNodesResponse;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.util.CollectionUtils;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@CustomLog
@Named
public class RestApiClient {

    private static final String LIVENESS_PATH = "/health/liveness";
    private static final int MAX_PAGES = 10;
    private static final String NETWORK = "/network/";
    private static final String NODES_PATH = "/network/nodes";
    private static final String PREFIX = "/api/v1";

    private final WebClient webClientRest;
    private final WebClient webClientRestJava;

    public RestApiClient(MonitorProperties monitorProperties, WebClient.Builder webClientBuilder) {
        final var rest = monitorProperties.getMirrorNode().getRest();
        final var restJava = monitorProperties.getMirrorNode().getRestJava();
        final var network = restJava != null ? restJava : rest;
        final var restUrl = rest.getBaseUrl();
        final var restJavaUrl = network.getBaseUrl();
        webClientRest = webClientBuilder
                .baseUrl(restUrl)
                .defaultHeaders(h -> h.setAccept(List.of(MediaType.APPLICATION_JSON)))
                .build();
        webClientRestJava = Objects.equals(restUrl, restJavaUrl)
                ? webClientRest
                : webClientRest.mutate().baseUrl(restJavaUrl).build();
        log.info("Connecting to mirror node REST API {}", restUrl);
        log.info("Connecting to mirror node REST Java API {}", restJavaUrl);

        // The address book decides which consensus nodes receive the operator signed transactions
        final boolean retrieveAddressBook = monitorProperties.getNodes().isEmpty()
                && monitorProperties.getNodeValidation().isRetrieveAddressBook();
        if (retrieveAddressBook && !network.isSecure()) {
            log.warn(
                    "Retrieving the address book from {} without TLS. Enable TLS for the mirror node REST API or configure nodes explicitly",
                    restJavaUrl);
        }
    }

    public <T> Mono<T> retrieve(Class<T> responseClass, String uri, Object... parameters) {
        final var webClient = uri.contains(NETWORK) ? webClientRestJava : webClientRest;
        return webClient
                .get()
                .uri(uri.replace(PREFIX, StringUtils.EMPTY), parameters)
                .retrieve()
                .bodyToMono(responseClass)
                .onErrorResume(Mono::error) // Needed for some reason to avoid onErrorDropped
                .name("rest")
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Requests the pending airdrops of an account alias from the REST Java API and returns only the status code.
     * Resolving an alias queries every database shard, so this checks the whole cluster with one light query.
     */
    public Mono<HttpStatusCode> getAirdropsStatusCode(final String alias) {
        return webClientRestJava
                .get()
                .uri("/accounts/{alias}/airdrops/pending?limit=1", alias)
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode()));
    }

    public Mono<BlocksResponse> getLatestBlock() {
        return webClientRest.get().uri("/blocks?limit=1&order=desc").retrieve().bodyToMono(BlocksResponse.class);
    }

    /**
     * Returns the status code of the REST API's liveness endpoint, which doesn't query the database.
     */
    public Mono<HttpStatusCode> getLivenessStatusCode() {
        return webClientRest
                .get()
                .uri(uri -> uri.replacePath(LIVENESS_PATH).build())
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode()));
    }

    public Flux<NetworkNode> getNodes() {
        return Flux.defer(() -> {
            final var next = new AtomicReference<>(NODES_PATH + "?limit=25");

            return Flux.defer(() -> retrieve(NetworkNodesResponse.class, next.getAndSet(null))
                            .doOnNext(r -> next.set(getNextNodesUri(r)))
                            .flatMapIterable(NetworkNodesResponse::getNodes))
                    .repeat(MAX_PAGES - 1, () -> next.get() != null);
        });
    }

    /**
     * Returns the URI of the next page of nodes, or null if pagination should stop. The next link comes from the
     * response body, so it is only followed when it's a relative reference to the nodes endpoint. This ensures a
     * response can never redirect the monitor to a different host or endpoint. An empty page also ends pagination.
     */
    private String getNextNodesUri(final NetworkNodesResponse response) {
        final var links = response.getLinks();
        final var next = links != null ? links.getNext() : null;

        if (StringUtils.isBlank(next) || CollectionUtils.isEmpty(response.getNodes())) {
            return null;
        }

        if (!isNodesUri(next)) {
            log.warn("Stopping node pagination due to invalid next link");
            return null;
        }

        return next;
    }

    private static boolean isNodesUri(final String uri) {
        try {
            final var parsed = new URI(uri);
            return parsed.getScheme() == null
                    && parsed.getRawAuthority() == null
                    && NODES_PATH.equals(Strings.CS.removeStart(parsed.getRawPath(), PREFIX));
        } catch (URISyntaxException e) {
            return false;
        }
    }
}

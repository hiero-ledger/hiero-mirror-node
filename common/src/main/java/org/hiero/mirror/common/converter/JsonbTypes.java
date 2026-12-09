// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.converter;

import static org.hiero.mirror.common.converter.ObjectToStringSerializer.OBJECT_MAPPER;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.hiero.mirror.common.domain.ListHolder;
import org.hiero.mirror.common.domain.clpr.ClprControlMessage;
import org.hiero.mirror.common.domain.clpr.ClprEndpoint;
import org.hiero.mirror.common.domain.clpr.ClprEndpointListHolder;
import org.hiero.mirror.common.domain.node.RegisteredServiceEndpoint;
import org.hiero.mirror.common.domain.node.ServiceEndpoint;
import org.hiero.mirror.common.domain.node.ServiceEndpointsHolder;
import org.hiero.mirror.common.domain.token.FixedFee;
import org.hiero.mirror.common.domain.token.FixedFeesHolder;
import org.hiero.mirror.common.domain.token.FractionalFee;
import org.hiero.mirror.common.domain.token.FractionalFeesHolder;
import org.hiero.mirror.common.domain.token.NftTransfer;
import org.hiero.mirror.common.domain.token.RoyaltyFee;
import org.hiero.mirror.common.domain.token.RoyaltyFeesHolder;
import org.hiero.mirror.common.domain.transaction.AccessList;
import org.hiero.mirror.common.domain.transaction.AccessListHolder;
import org.hiero.mirror.common.domain.transaction.Authorization;
import org.hiero.mirror.common.domain.transaction.AuthorizationListHolder;
import org.hiero.mirror.common.domain.transaction.ItemizedTransfer;
import org.hiero.mirror.common.domain.transaction.ItemizedTransferListHolder;
import org.hiero.mirror.common.domain.transaction.NftTransferListHolder;
import org.hiero.mirror.common.domain.tss.LedgerNodeContribution;
import org.hiero.mirror.common.domain.tss.LedgerNodeContributionListHolder;

/**
 * Every JSONB column type, converted by {@link JsonbToObjectConverter} and {@link ObjectToJsonbConverter}. A
 * {@link ListHolder} is stored as its bare JSON array, any other type as its JSON object. Types are listed explicitly
 * rather than registering {@link List} or {@link Object} as custom simple types, which makes Spring Data AOT traverse
 * unrelated classpath types (e.g. protobuf internals). Element lists are deserialized through {@link TypeReference}s so
 * no reflection is needed on the holders themselves.
 */
final class JsonbTypes {

    static final String JSONB = "jsonb";

    static final Map<Class<?>, Function<String, Object>> READERS = Map.ofEntries(
            Map.entry(
                    AccessListHolder.class,
                    json -> AccessListHolder.of(read(json, new TypeReference<List<AccessList>>() {}))),
            Map.entry(
                    AuthorizationListHolder.class,
                    json -> AuthorizationListHolder.of(read(json, new TypeReference<List<Authorization>>() {}))),
            Map.entry(ClprControlMessage.class, json -> read(json, new TypeReference<ClprControlMessage>() {})),
            Map.entry(
                    ClprEndpointListHolder.class,
                    json -> ClprEndpointListHolder.of(read(json, new TypeReference<List<ClprEndpoint>>() {}))),
            Map.entry(
                    FixedFeesHolder.class,
                    json -> FixedFeesHolder.of(read(json, new TypeReference<List<FixedFee>>() {}))),
            Map.entry(
                    FractionalFeesHolder.class,
                    json -> FractionalFeesHolder.of(read(json, new TypeReference<List<FractionalFee>>() {}))),
            Map.entry(
                    ItemizedTransferListHolder.class,
                    json -> ItemizedTransferListHolder.of(read(json, new TypeReference<List<ItemizedTransfer>>() {}))),
            Map.entry(
                    LedgerNodeContributionListHolder.class,
                    json -> LedgerNodeContributionListHolder.of(
                            read(json, new TypeReference<List<LedgerNodeContribution>>() {}))),
            Map.entry(
                    NftTransferListHolder.class,
                    json -> NftTransferListHolder.of(read(json, new TypeReference<List<NftTransfer>>() {}))),
            Map.entry(
                    RoyaltyFeesHolder.class,
                    json -> RoyaltyFeesHolder.of(read(json, new TypeReference<List<RoyaltyFee>>() {}))),
            Map.entry(ServiceEndpoint.class, json -> read(json, new TypeReference<ServiceEndpoint>() {})),
            Map.entry(
                    ServiceEndpointsHolder.class,
                    json -> ServiceEndpointsHolder.of(
                            read(json, new TypeReference<List<RegisteredServiceEndpoint>>() {}))));

    private JsonbTypes() {}

    private static <T> T read(String json, TypeReference<T> type) {
        try {
            return OBJECT_MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}

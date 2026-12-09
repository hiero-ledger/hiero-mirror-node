// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.addressbook.AddressBook;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.common.domain.addressbook.AddressBookServiceEndpoint;
import org.jspecify.annotations.NullMarked;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.RelationResolver;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.mapping.event.AfterConvertCallback;
import org.springframework.data.relational.core.mapping.event.BeforeConvertCallback;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;

/**
 * Loads and stamps the service endpoints of each {@link AddressBookEntry}.
 *
 * <p>The JPA {@code @OneToMany} joined the endpoints on both {@code consensus_timestamp} and {@code node_id}. Spring
 * Data JDBC's {@code @MappedCollection} only supports a single back-reference column, so it would load the endpoints
 * by {@code consensus_timestamp} alone, once for every entry, and read every endpoint of the address book for each
 * entry (an embedded composite id on the entry is rejected because the generated back-reference columns
 * {@code address_book_entry_consensus_timestamp}/{@code address_book_entry_node_id} do not exist). The
 * {@link #relationResolver(RelationResolver) relation resolver} skips that load, and this callback loads the endpoints
 * of an address book with one query and gives each entry the endpoints of its node. The {@code @MappedCollection}
 * still inserts the endpoints with their entry.
 *
 * <p>Once the back-reference columns of a composite id can be named
 * (<a href="https://github.com/spring-projects/spring-data-relational/issues/2288">spring-data-relational#2288</a>),
 * the entry can use a composite id mapped to {@code consensus_timestamp} and {@code node_id}, and this callback can be
 * removed.
 *
 * <p>The JPA join columns also wrote both key columns of the endpoints from their entry. Spring Data JDBC only writes
 * {@code consensus_timestamp} from the entry, as the back reference, and takes {@code node_id} from the endpoint
 * itself. So before an address book is saved, each endpoint is given the keys of its entry.
 *
 * <p>Callbacks only fire for the aggregate root, so {@link EntryCallback} does the same for an entry loaded or saved on
 * its own, and loads its endpoints by both key columns.
 */
@NullMarked
@RequiredArgsConstructor
public class AddressBookEntryEndpointCallback
        implements AfterConvertCallback<AddressBook>, BeforeConvertCallback<AddressBook> {

    private static final String CONSENSUS_TIMESTAMP = "consensus_timestamp";
    private static final String NODE_ID = "node_id";
    private static final String SERVICE_ENDPOINTS = "serviceEndpoints";

    private final DataAccessStrategy dataAccessStrategy;

    @Override
    public AddressBook onAfterConvert(AddressBook addressBook) {
        final var entries = addressBook.getEntries();
        if (entries == null || entries.isEmpty()) {
            return addressBook;
        }

        final var criteria = Criteria.where(CONSENSUS_TIMESTAMP).is(addressBook.getStartConsensusTimestamp());
        final var endpointsByNode = new HashMap<Long, Set<AddressBookServiceEndpoint>>();
        for (final var endpoint : findEndpoints(dataAccessStrategy, criteria)) {
            endpointsByNode
                    .computeIfAbsent(endpoint.getNodeId(), nodeId -> new HashSet<>())
                    .add(endpoint);
        }

        for (final var entry : entries) {
            entry.setServiceEndpoints(endpointsByNode.computeIfAbsent(entry.getNodeId(), nodeId -> new HashSet<>()));
        }

        return addressBook;
    }

    @Override
    public AddressBook onBeforeConvert(AddressBook addressBook) {
        final var entries = addressBook.getEntries();
        if (entries != null) {
            entries.forEach(AddressBookEntryEndpointCallback::stampEndpoints);
        }

        return addressBook;
    }

    /**
     * Wraps the relation resolver of the converter so Spring Data JDBC doesn't load
     * {@code AddressBookEntry.serviceEndpoints}, which the callbacks load instead.
     */
    public static RelationResolver relationResolver(RelationResolver delegate) {
        return (identifier, path) ->
                isServiceEndpoints(path.getLeafProperty()) ? List.of() : delegate.findAllByPath(identifier, path);
    }

    private static Iterable<AddressBookServiceEndpoint> findEndpoints(
            DataAccessStrategy dataAccessStrategy, Criteria criteria) {
        return dataAccessStrategy.findAll(Query.query(criteria), AddressBookServiceEndpoint.class);
    }

    private static boolean isServiceEndpoints(RelationalPersistentProperty property) {
        return property.getOwner().getType() == AddressBookEntry.class && SERVICE_ENDPOINTS.equals(property.getName());
    }

    // Replaces the endpoints with copies instead of changing them in place, since their keys are part of their hash
    // code
    private static void stampEndpoints(AddressBookEntry entry) {
        final var endpoints = entry.getServiceEndpoints();
        if (endpoints == null
                || endpoints.stream()
                        .allMatch(endpoint -> endpoint.getConsensusTimestamp() == entry.getConsensusTimestamp()
                                && endpoint.getNodeId() == entry.getNodeId())) {
            return;
        }

        final var stamped = new LinkedHashSet<AddressBookServiceEndpoint>(endpoints.size());
        for (final var endpoint : endpoints) {
            stamped.add(endpoint.toBuilder()
                    .consensusTimestamp(entry.getConsensusTimestamp())
                    .nodeId(entry.getNodeId())
                    .build());
        }
        entry.setServiceEndpoints(stamped);
    }

    @RequiredArgsConstructor
    public static class EntryCallback
            implements AfterConvertCallback<AddressBookEntry>, BeforeConvertCallback<AddressBookEntry> {

        private final DataAccessStrategy dataAccessStrategy;

        @Override
        public AddressBookEntry onAfterConvert(AddressBookEntry entry) {
            final var criteria = Criteria.where(CONSENSUS_TIMESTAMP)
                    .is(entry.getConsensusTimestamp())
                    .and(NODE_ID)
                    .is(entry.getNodeId());
            final var endpoints = new HashSet<AddressBookServiceEndpoint>();
            findEndpoints(dataAccessStrategy, criteria).forEach(endpoints::add);
            entry.setServiceEndpoints(endpoints);
            return entry;
        }

        @Override
        public AddressBookEntry onBeforeConvert(AddressBookEntry entry) {
            stampEndpoints(entry);
            return entry;
        }
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.HashSet;
import java.util.List;
import org.hiero.mirror.common.domain.addressbook.AddressBook;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.common.domain.addressbook.AddressBookServiceEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.Identifier;
import org.springframework.data.jdbc.core.convert.RelationResolver;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.sql.SqlIdentifier;

@ExtendWith(MockitoExtension.class)
class AddressBookEntryEndpointCallbackTest {

    private static final long TIMESTAMP = 100L;

    @Mock
    private DataAccessStrategy dataAccessStrategy;

    @Captor
    private ArgumentCaptor<Query> query;

    @Mock
    private RelationResolver relationResolver;

    @Test
    void entryCallbackLoadsEndpointsByBothKeyColumns() {
        final var endpoints = List.of(endpoint(1L, 0), endpoint(1L, 1));
        doReturn(endpoints).when(dataAccessStrategy).findAll(any(Query.class), eq(AddressBookServiceEndpoint.class));
        final var entry = entry(1L);

        new AddressBookEntryEndpointCallback.EntryCallback(dataAccessStrategy).onAfterConvert(entry);

        verify(dataAccessStrategy).findAll(query.capture(), eq(AddressBookServiceEndpoint.class));
        assertThat(query.getValue().getCriteria())
                .get()
                .hasToString("consensus_timestamp = " + TIMESTAMP + " AND node_id = 1");
        assertThat(entry.getServiceEndpoints()).containsExactlyInAnyOrderElementsOf(endpoints);
    }

    @Test
    void entryCallbackStampsEndpointsWithKeysOfTheirEntry() {
        final var entry = entry(1L);
        entry.setServiceEndpoints(new HashSet<>(List.of(endpoint(0L, 0), endpoint(0L, 1))));

        new AddressBookEntryEndpointCallback.EntryCallback(dataAccessStrategy).onBeforeConvert(entry);

        assertThat(entry.getServiceEndpoints())
                .hasSize(2)
                .extracting(AddressBookServiceEndpoint::getConsensusTimestamp, AddressBookServiceEndpoint::getNodeId)
                .containsOnly(tuple(TIMESTAMP, 1L));
        verifyNoInteractions(dataAccessStrategy);
    }

    @Test
    void keepsEndpointsWithKeysOfTheirEntry() {
        final var endpoints = new HashSet<>(List.of(endpoint(1L, 0), endpoint(1L, 1)));
        final var entry = entry(1L);
        entry.setServiceEndpoints(endpoints);
        final var addressBook = AddressBook.builder()
                .startConsensusTimestamp(TIMESTAMP)
                .entries(new HashSet<>(List.of(entry)))
                .build();

        new AddressBookEntryEndpointCallback(dataAccessStrategy).onBeforeConvert(addressBook);

        assertThat(entry.getServiceEndpoints()).isSameAs(endpoints);
    }

    @Test
    void loadsEndpointsOncePerAddressBook() {
        final var endpoints =
                List.of(endpoint(0L, 0), endpoint(0L, 1), endpoint(1L, 0), endpoint(1L, 1), endpoint(1L, 2));
        doReturn(endpoints).when(dataAccessStrategy).findAll(any(Query.class), eq(AddressBookServiceEndpoint.class));
        final var entry0 = entry(0L);
        final var entry1 = entry(1L);
        final var entry2 = entry(2L);
        final var addressBook = AddressBook.builder()
                .startConsensusTimestamp(TIMESTAMP)
                .entries(new HashSet<>(List.of(entry0, entry1, entry2)))
                .build();

        new AddressBookEntryEndpointCallback(dataAccessStrategy).onAfterConvert(addressBook);

        verify(dataAccessStrategy).findAll(query.capture(), eq(AddressBookServiceEndpoint.class));
        assertThat(query.getValue().getCriteria()).get().hasToString("consensus_timestamp = " + TIMESTAMP);
        assertThat(entry0.getServiceEndpoints()).containsExactlyInAnyOrderElementsOf(endpoints.subList(0, 2));
        assertThat(entry1.getServiceEndpoints()).containsExactlyInAnyOrderElementsOf(endpoints.subList(2, 5));
        assertThat(entry2.getServiceEndpoints()).isEmpty();
    }

    @Test
    void relationResolverSkipsServiceEndpoints() {
        final var mappingContext = new JdbcMappingContext();
        final var entriesPath = mappingContext.getPersistentPropertyPath("entries", AddressBook.class);
        final var identifier = Identifier.of(SqlIdentifier.unquoted("consensus_timestamp"), TIMESTAMP, Long.class);
        final List<Object> entries = List.of(entry(0L));
        doReturn(entries).when(relationResolver).findAllByPath(identifier, entriesPath);
        final var resolver = AddressBookEntryEndpointCallback.relationResolver(relationResolver);

        assertThat(resolver.findAllByPath(identifier, entriesPath)).isEqualTo(entries);
        assertThat(resolver.findAllByPath(
                        identifier,
                        mappingContext.getPersistentPropertyPath("entries.serviceEndpoints", AddressBook.class)))
                .isEmpty();
        assertThat(resolver.findAllByPath(
                        identifier,
                        mappingContext.getPersistentPropertyPath("serviceEndpoints", AddressBookEntry.class)))
                .isEmpty();
        verify(relationResolver).findAllByPath(identifier, entriesPath);
    }

    @Test
    void skipsAddressBookWithoutEntries() {
        final var addressBook =
                AddressBook.builder().startConsensusTimestamp(TIMESTAMP).build();

        new AddressBookEntryEndpointCallback(dataAccessStrategy).onAfterConvert(addressBook);

        verifyNoInteractions(dataAccessStrategy);
    }

    @Test
    void stampsEndpointsWithKeysOfTheirEntry() {
        final var otherTimestamp =
                endpoint(1L, 0).toBuilder().consensusTimestamp(TIMESTAMP + 1).build();
        final var entry = entry(1L);
        entry.setServiceEndpoints(new HashSet<>(List.of(otherTimestamp, endpoint(0L, 1))));
        final var addressBook = AddressBook.builder()
                .startConsensusTimestamp(TIMESTAMP)
                .entries(new HashSet<>(List.of(entry)))
                .build();

        new AddressBookEntryEndpointCallback(dataAccessStrategy).onBeforeConvert(addressBook);

        assertThat(entry.getServiceEndpoints())
                .hasSize(2)
                .extracting(AddressBookServiceEndpoint::getConsensusTimestamp, AddressBookServiceEndpoint::getNodeId)
                .containsOnly(tuple(TIMESTAMP, 1L));
        verifyNoInteractions(dataAccessStrategy);
    }

    private AddressBookEntry entry(long nodeId) {
        return AddressBookEntry.builder()
                .consensusTimestamp(TIMESTAMP)
                .nodeId(nodeId)
                .build();
    }

    private AddressBookServiceEndpoint endpoint(long nodeId, int index) {
        return AddressBookServiceEndpoint.builder()
                .consensusTimestamp(TIMESTAMP)
                .ipAddressV4("127.0.0." + nodeId)
                .nodeId(nodeId)
                .port(50211 + index)
                .domainName("")
                .build();
    }
}

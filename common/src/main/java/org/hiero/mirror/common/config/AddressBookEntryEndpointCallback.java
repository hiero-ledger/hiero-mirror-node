// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import org.hiero.mirror.common.domain.addressbook.AddressBook;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.springframework.data.relational.core.mapping.event.AfterConvertCallback;

/**
 * Scopes each {@link AddressBookEntry}'s service endpoints to its own node.
 *
 * <p>The JPA {@code @OneToMany} joined the endpoints on both {@code consensus_timestamp} and {@code node_id}. Spring
 * Data JDBC's {@code @MappedCollection} only supports a single back-reference column, so the endpoints are loaded by
 * {@code consensus_timestamp} alone, causing every entry in an address book to receive all of that book's endpoints
 * (an embedded composite id on the entry is rejected because the generated back-reference columns
 * {@code address_book_entry_consensus_timestamp}/{@code address_book_entry_node_id} do not exist). The correct set for
 * an entry is exactly the loaded endpoints whose {@code node_id} matches the entry, so this callback restores JPA
 * parity by dropping the cross-node endpoints after conversion, without an additional query.
 *
 * <p>Callbacks only fire for the aggregate root being loaded, so {@link EntryCallback} applies the same scoping when an
 * entry is loaded on its own rather than as part of an {@link AddressBook}.
 */
public class AddressBookEntryEndpointCallback implements AfterConvertCallback<AddressBook> {

    @Override
    public AddressBook onAfterConvert(AddressBook addressBook) {
        final var entries = addressBook.getEntries();
        if (entries == null) {
            return addressBook;
        }

        entries.forEach(AddressBookEntryEndpointCallback::scopeEndpoints);
        return addressBook;
    }

    private static AddressBookEntry scopeEndpoints(AddressBookEntry entry) {
        final var endpoints = entry.getServiceEndpoints();
        if (endpoints == null) {
            return entry;
        }

        endpoints.removeIf(endpoint -> endpoint.getNodeId() != entry.getNodeId());
        return entry;
    }

    public static class EntryCallback implements AfterConvertCallback<AddressBookEntry> {

        @Override
        public AddressBookEntry onAfterConvert(AddressBookEntry entry) {
            return scopeEndpoints(entry);
        }
    }
}

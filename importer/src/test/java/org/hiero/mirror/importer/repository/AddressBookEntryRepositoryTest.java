// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class AddressBookEntryRepositoryTest extends ImporterIntegrationTest {

    private final AddressBookEntryRepository addressBookEntryRepository;

    @Test
    void save() {
        var addressBookEntry = domainBuilder.addressBookEntry().get();
        addressBookEntryRepository.save(addressBookEntry);
        assertThat(addressBookEntryRepository.findById(addressBookEntry.getId()))
                .get()
                .isEqualTo(addressBookEntry);
    }

    @Test
    void serviceEndpointsAreScopedPerEntry() {
        // given two entries in the same address book, each with its own endpoints
        final long timestamp = domainBuilder.timestamp();
        final var entry0 = addressBookEntryRepository.save(addressBookEntry(timestamp, 0L, 2));
        final var entry1 = addressBookEntryRepository.save(addressBookEntry(timestamp, 1L, 3));

        // when / then each entry is loaded with only its own node's endpoints
        assertThat(addressBookEntryRepository.findById(entry0.getId()))
                .get()
                .satisfies(entry -> assertEndpoints(entry, 2));
        assertThat(addressBookEntryRepository.findById(entry1.getId()))
                .get()
                .satisfies(entry -> assertEndpoints(entry, 3));
        assertThat(addressBookEntryRepository.findAll())
                .hasSize(2)
                .allSatisfy(entry -> assertEndpoints(entry, entry.getNodeId() == 0L ? 2 : 3));
    }

    private AddressBookEntry addressBookEntry(long consensusTimestamp, long nodeId, int endpoints) {
        final var entry = domainBuilder
                .addressBookEntry(endpoints)
                .customize(e -> e.consensusTimestamp(consensusTimestamp).nodeId(nodeId))
                .get();
        entry.getServiceEndpoints().forEach(endpoint -> {
            endpoint.setConsensusTimestamp(consensusTimestamp);
            endpoint.setNodeId(nodeId);
        });
        return entry;
    }

    private void assertEndpoints(AddressBookEntry entry, int expectedCount) {
        assertThat(entry.getServiceEndpoints())
                .hasSize(expectedCount)
                .allSatisfy(endpoint -> assertThat(endpoint.getNodeId()).isEqualTo(entry.getNodeId()));
    }
}

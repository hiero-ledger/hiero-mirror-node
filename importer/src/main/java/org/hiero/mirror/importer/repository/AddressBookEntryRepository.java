// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import java.util.Optional;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.Repository;

/**
 * Only consensus_timestamp is mapped as the Spring Data id, and every entry of an address book shares it, so the
 * id-based CrudRepository methods would act on all entries of the book. Only the methods below are exposed instead.
 */
public interface AddressBookEntryRepository extends Repository<AddressBookEntry, AddressBookEntry.Id> {

    long count();

    Iterable<AddressBookEntry> findAll();

    // The service endpoints mapped collection doesn't support a composite embedded id, so query both key columns
    @Query("select * from address_book_entry where consensus_timestamp = :#{#id.consensusTimestamp}"
            + " and node_id = :#{#id.nodeId}")
    Optional<AddressBookEntry> findById(AddressBookEntry.Id id);

    <S extends AddressBookEntry> S save(S entity);
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import java.util.Optional;
import org.hiero.mirror.common.domain.addressbook.AddressBook;
import org.hiero.mirror.common.repository.InsertUpdateRepository;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface AddressBookRepository extends CrudRepository<AddressBook, Long>, InsertUpdateRepository<AddressBook> {
    @Query(
            "select * from address_book where start_consensus_timestamp <= :consensusTimestamp and file_id = :encodedFileId order by "
                    + "start_consensus_timestamp desc limit 1")
    Optional<AddressBook> findLatest(long consensusTimestamp, long encodedFileId);

    @Modifying
    @Query("update address_book set end_consensus_timestamp = :endConsensusTimestamp"
            + " where start_consensus_timestamp = :startConsensusTimestamp")
    int updateEndConsensusTimestamp(long startConsensusTimestamp, long endConsensusTimestamp);
}

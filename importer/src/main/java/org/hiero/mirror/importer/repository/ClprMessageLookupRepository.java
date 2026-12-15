// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import org.hiero.mirror.common.domain.clpr.ClprMessageLookup;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface ClprMessageLookupRepository
        extends CrudRepository<ClprMessageLookup, ClprMessageLookup.Id>, RetentionRepository {

    @Modifying
    @Override
    @Query(
            value = "delete from clpr_message_lookup where upper(timestamp_range) <= :consensusTimestamp",
            nativeQuery = true)
    int prune(long consensusTimestamp);
}

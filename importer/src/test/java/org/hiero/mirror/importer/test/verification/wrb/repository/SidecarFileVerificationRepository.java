// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.test.verification.wrb.repository;

import java.util.List;
import org.hiero.mirror.common.domain.transaction.SidecarFile;
import org.hiero.mirror.importer.repository.SidecarFileRepository;
import org.springframework.data.jdbc.repository.query.Query;

@WrbRepository
public interface SidecarFileVerificationRepository extends SidecarFileRepository {

    @Query("""
            select * from sidecar_file
            where consensus_end <= :consensusEnd
            order by consensus_end, id
            """)
    List<SidecarFile> findAllByConsensusEndLessThanEqualOrderByConsensusEndAscIndexAsc(long consensusEnd);
}

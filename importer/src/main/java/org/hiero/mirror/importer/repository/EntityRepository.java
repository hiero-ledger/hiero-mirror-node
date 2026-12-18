// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import java.util.List;
import java.util.Optional;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.repository.InsertUpdateRepository;
import org.hiero.mirror.importer.domain.EvmAddressMapping;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.transaction.annotation.Transactional;

public interface EntityRepository extends CrudRepository<Entity, Long>, InsertUpdateRepository<Entity> {
    @Query("select id from entity where alias = :alias and deleted <> true order by id desc limit 1")
    Optional<Long> findByAlias(byte[] alias);

    @Query("select id from entity where evm_address = :evmAddress and deleted <> true order by id desc limit 1")
    Optional<Long> findByEvmAddress(byte[] evmAddress);

    @Query("select evm_address,id from entity where id in (:ids) and length(evm_address) > 0")
    List<EvmAddressMapping> findEvmAddressesByIds(Iterable<? extends Long> ids);

    @Modifying
    @Query("update entity set type = 'CONTRACT' where id in (:ids) and type <> 'CONTRACT'")
    @Transactional
    int updateContractType(Iterable<Long> ids);
}

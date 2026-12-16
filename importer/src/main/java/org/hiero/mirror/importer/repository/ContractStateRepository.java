// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import org.hiero.mirror.common.domain.contract.ContractState;
import org.springframework.data.repository.CrudRepository;

public interface ContractStateRepository extends CrudRepository<ContractState, ContractState.Id> {}

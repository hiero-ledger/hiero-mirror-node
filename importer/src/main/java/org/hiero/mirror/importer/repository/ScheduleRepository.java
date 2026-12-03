// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import org.hiero.mirror.common.domain.schedule.Schedule;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface ScheduleRepository extends CrudRepository<Schedule, Long> {

    @Query(value = "select payer_account_id from schedule where schedule_id = :scheduleId", nativeQuery = true)
    @Nullable
    Long findPayerAccountId(final long scheduleId);
}

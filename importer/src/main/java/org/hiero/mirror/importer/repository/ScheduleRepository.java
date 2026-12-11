// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import org.hiero.mirror.common.domain.schedule.Schedule;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;

public interface ScheduleRepository extends CrudRepository<Schedule, Long> {

    @Query("select payer_account_id from schedule where schedule_id = :scheduleId")
    @Nullable
    Long findPayerAccountId(final long scheduleId);
}

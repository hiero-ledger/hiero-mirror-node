// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

/**
 * Writes an aggregate with a single statement, for callers that know whether its row exists. Unlike save(), neither
 * method reads the row first. Implemented by {@link MergingJdbcRepository}, so a repository only has to extend this
 * interface.
 */
public interface InsertUpdateRepository<T> {

    /** Inserts the aggregate. Fails if its row already exists and the table has a primary key. */
    <S extends T> S insert(S instance);

    /**
     * Updates the aggregate's row. Spring Data JDBC doesn't check the update count of an aggregate without a version,
     * so a missing row is silently left as is: only call it for a row known to exist.
     */
    <S extends T> S update(S instance);
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import jakarta.inject.Named;
import java.util.Optional;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reads record files from the primary database, so a block the REST API already returned is never missing here. Only
 * the columns web3 uses are mapped: consensus end, consensus start, hash and index.
 */
@NullMarked
@Named
public final class RecordFileRepository {

    // The % is appended to the bound value rather than in SQL, so the planner sees a constant prefix and can use the
    // record_file__hash index. A pattern built in SQL, such as concat(:hash, '%'), forces a full table scan.
    static final String FIND_BY_HASH = RecordFileRepository.SELECT + "where hash like :hash";

    private static final String SELECT = "select consensus_end, consensus_start, hash, index from record_file ";
    private static final RowMapper<RecordFile> ROW_MAPPER = (rs, _) -> RecordFile.builder()
            .consensusEnd(rs.getLong("consensus_end"))
            .consensusStart(rs.getLong("consensus_start"))
            .hash(rs.getString("hash"))
            .index(rs.getLong("index"))
            .build();

    private final JdbcClient jdbcClient;

    public RecordFileRepository(@Qualifier("primaryJdbcClient") final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<RecordFile> findByHash(final String hash) {
        return query(FIND_BY_HASH, "hash", hash + "%");
    }

    public Optional<RecordFile> findByIndex(final long index) {
        return query(SELECT + "where index = :index", "index", index);
    }

    public Optional<RecordFile> findByTimestamp(final long timestamp) {
        return query(
                SELECT + "where consensus_end >= :timestamp order by consensus_end asc limit 1",
                "timestamp",
                timestamp);
    }

    public Optional<RecordFile> findEarliest() {
        return jdbcClient
                .sql(SELECT + "order by index asc limit 1")
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<RecordFile> findLatest() {
        return jdbcClient
                .sql(SELECT + "order by consensus_end desc limit 1")
                .query(ROW_MAPPER)
                .optional();
    }

    private Optional<RecordFile> query(final String sql, final String name, final Object value) {
        return jdbcClient.sql(sql).param(name, value).query(ROW_MAPPER).optional();
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.ResultSetExtractor;

/**
 * Reads the first column of a query returning at most one row as a byte array, or null when there's no row. Spring
 * Data JDBC treats a byte[] return type as a collection of bytes, so query methods returning a single bytea column as
 * byte[] or Optional&lt;byte[]&gt; read it with this extractor.
 */
public final class ByteArrayResultSetExtractor implements ResultSetExtractor<byte @Nullable []> {

    @Override
    public byte @Nullable [] extractData(final ResultSet rs) throws SQLException {
        if (!rs.next()) {
            return null;
        }

        final var value = rs.getBytes(1);
        if (rs.next()) {
            throw new IncorrectResultSizeDataAccessException(1);
        }

        return value;
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.IncorrectResultSizeDataAccessException;

final class ByteArrayResultSetExtractorTest {

    private final ByteArrayResultSetExtractor extractor = new ByteArrayResultSetExtractor();
    private final ResultSet resultSet = mock(ResultSet.class);

    @Test
    void noRow() throws SQLException {
        assertThat(extractor.extractData(resultSet)).isNull();
    }

    @Test
    void oneRow() throws SQLException {
        final var value = new byte[] {1, 2, 3};
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getBytes(1)).thenReturn(value);

        assertThat(extractor.extractData(resultSet)).isEqualTo(value);
    }

    @Test
    void oneRowWithNull() throws SQLException {
        when(resultSet.next()).thenReturn(true, false);

        assertThat(extractor.extractData(resultSet)).isNull();
    }

    @Test
    void moreThanOneRow() throws SQLException {
        when(resultSet.next()).thenReturn(true, true, false);

        assertThatThrownBy(() -> extractor.extractData(resultSet))
                .isInstanceOf(IncorrectResultSizeDataAccessException.class);
    }
}

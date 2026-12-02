// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import javax.sql.DataSource;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "hiero.mirror.importer.db.load-balance=false")
final class LoadBalanceIntegrationTest extends ImporterIntegrationTest {

    private static final String PREFIX = "/* NO PGPOOL LOAD BALANCE */\n";
    private static final String SQL = "select current_query()";

    @Autowired
    @Qualifier("flywayDataSource")
    private DataSource flywayDataSource;

    @Autowired
    private NamedParameterJdbcOperations namedParameterJdbcOperations;

    @Test
    void prefixesSpringDataJdbcQueries() {
        // Spring Data JDBC repositories execute their queries through this bean
        assertThat(namedParameterJdbcOperations.queryForObject(SQL, Map.of(), String.class))
                .isEqualTo(PREFIX + SQL);
    }

    @Test
    void prefixesJdbcPreparedStatements() {
        // Passing arguments makes JdbcTemplate use a PreparedStatement
        assertThat(jdbcOperations.queryForObject(SQL, String.class, new Object[0]))
                .isEqualTo(PREFIX + SQL);
    }

    @Test
    void prefixesJdbcStatements() {
        // Without arguments JdbcTemplate uses a plain Statement, passing the SQL to executeQuery
        assertThat(jdbcOperations.queryForObject(SQL, String.class)).isEqualTo(PREFIX + SQL);
    }

    @Test
    void leavesFlywayQueriesUnchanged() {
        assertThat(new JdbcTemplate(flywayDataSource).queryForObject(SQL, String.class))
                .isEqualTo(SQL);
    }
}

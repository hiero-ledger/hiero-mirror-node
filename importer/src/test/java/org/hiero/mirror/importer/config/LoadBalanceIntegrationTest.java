// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.config;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import javax.sql.DataSource;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "hiero.mirror.importer.db.load-balance=false")
final class LoadBalanceIntegrationTest extends ImporterIntegrationTest {

    private static final String SQL = "select current_query()";
    private static final String PREFIX = "/* NO PGPOOL LOAD BALANCE */\n";

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    @Qualifier("flywayDataSource")
    private DataSource flywayDataSource;

    @Test
    void prefixesJpaQueries() {
        assertThat(entityManager.createNativeQuery(SQL, String.class).getSingleResult())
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

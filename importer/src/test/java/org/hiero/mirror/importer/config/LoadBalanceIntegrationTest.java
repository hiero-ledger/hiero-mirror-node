// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import javax.sql.DataSource;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.hiero.mirror.importer.repository.ReconciliationJobRepository;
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

    @Autowired
    private ReconciliationJobRepository reconciliationJobRepository;

    @Test
    void prefixesSpringDataJdbcQueries() {
        // Spring Data JDBC repositories execute their @Query and derived query methods through this bean
        assertThat(namedParameterJdbcOperations.queryForObject(SQL, Map.of(), String.class))
                .isEqualTo(PREFIX + SQL);
    }

    @Test
    void prefixesSpringDataJdbcRepositoryStatements() {
        // CRUD methods such as save run through the data access strategy, which has its own JDBC template. The trigger
        // fails the statement with the SQL as the database received it. Only the schema owner can create it.
        final var ownerJdbcOperations = new JdbcTemplate(flywayDataSource);
        ownerJdbcOperations.execute("""
                create function fail_with_current_query() returns trigger language plpgsql as $$
                begin
                  raise exception '%', current_query();
                end
                $$;
                create trigger fail_with_current_query before insert or update on reconciliation_job
                  for each row execute function fail_with_current_query();
                """);

        try {
            final var reconciliationJob = domainBuilder.reconciliationJob().get();
            assertThatThrownBy(() -> reconciliationJobRepository.save(reconciliationJob))
                    .rootCause()
                    .hasMessageStartingWith("ERROR: " + PREFIX)
                    .hasMessageContaining("reconciliation_job");
        } finally {
            ownerJdbcOperations.execute("drop function fail_with_current_query() cascade");
        }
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

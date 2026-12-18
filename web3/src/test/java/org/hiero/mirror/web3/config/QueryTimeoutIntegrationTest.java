// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.hiero.mirror.web3.repository.RecordFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.CannotCreateTransactionException;

@RequiredArgsConstructor
final class QueryTimeoutIntegrationTest extends Web3IntegrationTest {

    private final DataSource dataSource;
    private final EntityRepository entityRepository;
    private final JdbcOperations jdbcOperations;
    private final RecordFileRepository recordFileRepository;
    private final Web3Properties web3Properties;
    private final ObjectProvider<Web3Properties> web3PropertiesProvider;

    @Test
    @Timeout(30)
    void recordsRepositoryQueryCanceledByTheDatabase() throws Exception {
        // Another transaction holds an exclusive lock, so the query waits until the database cancels it. A statement
        // timeout cancels a query the same way.
        ContractCallContext.get().setApi(ApiEndpointName.CALL);
        try (final var connection = dataSource.getConnection();
                final var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("lock table entity in access exclusive mode");
            final var canceller = Thread.ofVirtual().start(() -> cancelQueryWaitingFor(connection));
            try {
                assertThatThrownBy(entityRepository::findMaxId).isInstanceOf(QueryTimeoutException.class);
                assertThat(ContractCallContext.get().isQueryCanceled()).isTrue();
            } finally {
                canceller.join();
                connection.rollback();
            }
        }
    }

    @Test
    void rejectsJdbcPreparedQueryAfterDeadline() {
        // Passing arguments makes JdbcTemplate use a PreparedStatement
        assertExpired(() -> jdbcOperations.queryForObject("select 1", Integer.class, new Object[0]));
    }

    @Test
    void rejectsJdbcQueryAfterDeadline() {
        // Without arguments JdbcTemplate uses a plain Statement, passing the SQL to executeQuery
        assertExpired(() -> jdbcOperations.queryForObject("select 1", Integer.class));
    }

    @Test
    void rejectsJpaQueryAfterDeadline() {
        assertExpired(entityRepository::findMaxId);
    }

    @Test
    void rejectsPrimaryPoolQueryAfterDeadline() throws SQLException {
        try (final var primaryDataSource = PrimaryDataSourceConfigurationTest.createPrimaryDataSource(dataSource)) {
            final ObjectProvider<HikariDataSource> primaryDataSourceProvider = mock();
            when(primaryDataSourceProvider.getIfAvailable()).thenReturn(primaryDataSource);
            final var jdbcClient = new PrimaryDataSourceConfiguration()
                    .primaryJdbcClient(dataSource, primaryDataSourceProvider, web3PropertiesProvider);

            assertExpired(() -> jdbcClient.sql("select 1").query(Integer.class).single());
        }
    }

    @Test
    void rejectsRecordFileQueryAfterDeadline() {
        assertExpired(recordFileRepository::findLatest);
    }

    @Test
    void rejectsTransactionalJpaQueryAfterDeadline() {
        // CrudRepository methods begin a read-only transaction, which obtains its connection up front. Spring wraps the
        // timeout raised there, and GenericControllerAdvice maps it to the same response as an unwrapped one
        withExpiredDeadline(() -> assertThatThrownBy(() -> entityRepository.findById(1L))
                .isInstanceOf(CannotCreateTransactionException.class)
                .rootCause()
                .isInstanceOf(QueryTimeoutException.class)
                .hasMessageContaining("Transaction timed out after"));
    }

    @SneakyThrows
    private static void cancelQueryWaitingFor(final Connection lockHolder) {
        try (final var cancel = lockHolder.prepareStatement("""
                select pg_cancel_backend(pid)
                from pg_stat_activity
                where wait_event_type = 'Lock' and pid <> pg_backend_pid()
                """)) {
            while (true) {
                try (final var resultSet = cancel.executeQuery()) {
                    if (resultSet.next() && resultSet.getBoolean(1)) {
                        return;
                    }
                }
                Thread.sleep(50L);
            }
        }
    }

    private void assertExpired(final ThrowingCallable query) {
        withExpiredDeadline(() -> assertThatThrownBy(query)
                .isInstanceOf(QueryTimeoutException.class)
                .hasMessageContaining("Transaction timed out after"));
    }

    private void withExpiredDeadline(final Runnable assertion) {
        ContractCallContext.get().setApi(ApiEndpointName.CALL);
        final var response = web3Properties.getApi(ApiEndpointName.CALL).getResponse();
        final var timeout = response.getTimeout();
        try {
            response.setTimeout(Duration.ZERO);
            assertion.run();
        } finally {
            response.setTimeout(timeout);
        }
    }
}

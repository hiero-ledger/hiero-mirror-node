// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.repository.EntityRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.transaction.CannotCreateTransactionException;

@RequiredArgsConstructor
final class QueryTimeoutIntegrationTest extends Web3IntegrationTest {

    private final EntityRepository entityRepository;
    private final JdbcOperations jdbcOperations;
    private final Web3Properties web3Properties;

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
    void rejectsRepositoryQueryAfterDeadline() {
        assertExpired(entityRepository::findMaxId);
    }

    @Test
    void rejectsTransactionalRepositoryQueryAfterDeadline() {
        // Spring Data JDBC CrudRepository methods begin a read-only transaction, which obtains its connection up front.
        // Spring wraps the timeout raised there, and GenericControllerAdvice maps it to the same response as an
        // unwrapped one
        withExpiredDeadline(() -> assertThatThrownBy(() -> entityRepository.findById(1L))
                .isInstanceOf(CannotCreateTransactionException.class)
                .rootCause()
                .isInstanceOf(QueryTimeoutException.class)
                .hasMessageContaining("Transaction timed out after"));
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

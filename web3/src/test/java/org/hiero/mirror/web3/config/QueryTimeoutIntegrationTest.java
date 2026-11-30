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

@RequiredArgsConstructor
final class QueryTimeoutIntegrationTest extends Web3IntegrationTest {

    private final EntityRepository entityRepository;
    private final JdbcOperations jdbcOperations;
    private final Web3Properties web3Properties;

    @Test
    void rejectsJpaQueryAfterDeadline() {
        assertExpired(entityRepository::findMaxId);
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

    private void assertExpired(ThrowingCallable query) {
        ContractCallContext.get().setApi(ApiEndpointName.CALL);
        var response = web3Properties.getApi(ApiEndpointName.CALL).getResponse();
        var timeout = response.getTimeout();
        try {
            response.setTimeout(Duration.ZERO);
            assertThatThrownBy(query)
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
        } finally {
            response.setTimeout(timeout);
        }
    }
}

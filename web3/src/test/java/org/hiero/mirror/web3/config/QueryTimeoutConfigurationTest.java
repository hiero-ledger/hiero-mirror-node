// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import javax.sql.DataSource;
import lombok.SneakyThrows;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.UncategorizedSQLException;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
final class QueryTimeoutConfigurationTest {

    @Mock
    private Connection connection;

    @Mock
    private DataSource dataSource;

    @Mock
    private Statement statement;

    private final Web3Properties web3Properties = new Web3Properties();

    @Mock
    private ObjectProvider<Web3Properties> web3PropertiesProvider;

    @Test
    void endpointTimeoutAppliesOnlyToItsEndpoint() {
        // given
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        web3Properties.getApi().put(ApiEndpointName.OPCODES, apiProperties(Duration.ofSeconds(10L)));
        final var wrapped = wrap();

        // when, then — a different endpoint on the same DataSource uses its own timeout
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.OPCODES);
            prepareStatement(wrapped);
            return null;
        });
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(() -> prepareStatement(wrapped)).isInstanceOf(QueryTimeoutException.class);
            return null;
        });
    }

    @Test
    void endpointTimeoutIsUsed() throws SQLException {
        // given — the call endpoint timeout has already elapsed, but the opcodes endpoint allows more time
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        web3Properties.getApi().put(ApiEndpointName.OPCODES, apiProperties(Duration.ofSeconds(10L)));
        final var wrapped = wrap();

        // when
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.OPCODES);
            prepareStatement(wrapped);
            return null;
        });

        // then
        verify(connection).prepareStatement("select 1");
    }

    @Test
    void noTimeoutBeforeDeadline() throws SQLException {
        final var wrapped = wrap();
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            prepareStatement(wrapped);
            return null;
        });
        verify(connection).prepareStatement("select 1");
    }

    @Test
    void noTimeoutOutsideContractCallContext() throws SQLException {
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        wrap().getConnection().prepareStatement("select 1");
        verify(connection).prepareStatement("select 1");
        verifyNoInteractions(web3PropertiesProvider);
    }

    @Test
    void noTimeoutWithCredentialsOutsideContractCallContext() throws SQLException {
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        when(dataSource.getConnection("user", "password")).thenReturn(connection);
        wrap().getConnection("user", "password").prepareStatement("select 1");
        verify(dataSource).getConnection("user", "password");
        verify(connection).prepareStatement("select 1");
    }

    @Test
    void nonDataSourceBeanIsLeftUntouched() {
        final var bean = new Object();
        assertThat(postProcessor().postProcessAfterInitialization(bean, "bean")).isSameAs(bean);
    }

    @Test
    void otherDataSourceBeanIsLeftUntouched() {
        assertThat(postProcessor().postProcessAfterInitialization(dataSource, "otherDataSource"))
                .isSameAs(dataSource);
    }

    @Test
    void plainStatementTimesOutPastDeadline() throws SQLException {
        // given
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        when(connection.createStatement()).thenReturn(statement);
        final var wrappedConnection = wrap().getConnection();

        // when, then — the deadline is checked when the SQL is executed, not when the statement is created
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            final var created = createStatement(wrappedConnection);
            assertThatThrownBy(() -> created.executeQuery("select 1"))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
        verify(statement, never()).executeQuery("select 1");
    }

    @Test
    void preparedStatementTimesOutPastDeadline() throws SQLException {
        // given — the connection was obtained before the deadline passed
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        final var wrappedConnection = wrap().getConnection();

        // when, then
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(() -> wrappedConnection.prepareStatement("select 1"))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
        verify(connection, never()).prepareStatement("select 1");
    }

    @ParameterizedTest
    @CsvSource({"57014, true", "57P01, false", "08006, false"})
    void queryCanceledIsRecordedOnlyForItsSqlState(final String sqlState, final boolean canceled) {
        // JdbcTemplate has already translated the SQLException, which the translator finds among the causes.
        final var exception = jdbcException(sqlState);
        final var translator = new QueryTimeoutConfiguration().queryCanceledRecorder();

        ContractCallContext.run(context -> {
            assertThat(translator.translateExceptionIfPossible(exception)).isNull();
            assertThat(context.isQueryCanceled()).isEqualTo(canceled);
            return null;
        });
    }

    @Test
    void queryCanceledOutsideContractCallContextIsIgnored() {
        final var exception = jdbcException("57014");
        final var translator = new QueryTimeoutConfiguration().queryCanceledRecorder();

        assertThat(translator.translateExceptionIfPossible(exception)).isNull();
    }

    @Test
    void resolvesPropertiesForEachDeadlineCheck() throws SQLException {
        final var wrappedConnection = wrap().getConnection();
        final var expiredProperties = new Web3Properties();
        expiredProperties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        when(web3PropertiesProvider.getObject()).thenReturn(web3Properties, expiredProperties);

        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            prepareStatement(wrappedConnection);
            assertThatThrownBy(() -> wrappedConnection.prepareStatement("select 1"))
                    .isInstanceOf(QueryTimeoutException.class);
            return null;
        });

        verify(connection).prepareStatement("select 1");
    }

    @Test
    void timesOutBeforeObtainingConnectionPastDeadline() throws SQLException {
        // given
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        final var wrapped = wrap();

        // when, then — fails without taking a connection from the pool
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(wrapped::getConnection)
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
        verify(dataSource, never()).getConnection();
    }

    @Test
    void timesOutBeforeObtainingConnectionWithCredentialsPastDeadline() throws SQLException {
        // given
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        final var wrapped = wrap();

        // when, then — fails without taking a connection from the pool
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(() -> wrapped.getConnection("user", "password"))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
        verify(dataSource, never()).getConnection("user", "password");
    }

    @Test
    void timesOutPastDeadline() {
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        final var wrapped = wrap();
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(() -> prepareStatement(wrapped))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
    }

    private static ApiProperties apiProperties(final Duration timeout) {
        final var apiProperties = new ApiProperties();
        apiProperties.getResponse().setTimeout(timeout);
        return apiProperties;
    }

    @SneakyThrows
    private Statement createStatement(final Connection wrapped) {
        return wrapped.createStatement();
    }

    private static UncategorizedSQLException jdbcException(final String sqlState) {
        return new UncategorizedSQLException("query", "select 1", new SQLException("statement failed", sqlState));
    }

    private BeanPostProcessor postProcessor() {
        when(web3PropertiesProvider.getObject()).thenReturn(web3Properties);
        return QueryTimeoutConfiguration.queryTimeoutDataSourcePostProcessor(web3PropertiesProvider);
    }

    @SneakyThrows
    private void prepareStatement(final DataSource wrapped) {
        wrapped.getConnection().prepareStatement("select 1");
    }

    @SneakyThrows
    private void prepareStatement(final Connection wrapped) {
        wrapped.prepareStatement("select 1");
    }

    @SneakyThrows
    private DataSource wrap() {
        when(dataSource.getConnection()).thenReturn(connection);
        return (DataSource) postProcessor().postProcessAfterInitialization(dataSource, "dataSource");
    }
}

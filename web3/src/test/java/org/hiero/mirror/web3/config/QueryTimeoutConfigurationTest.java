// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.dao.QueryTimeoutException;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
final class QueryTimeoutConfigurationTest {

    private final Web3Properties web3Properties = new Web3Properties();

    @Mock
    private Connection connection;

    @Mock
    private DataSource dataSource;

    @Mock
    private Statement statement;

    @Mock
    private ObjectProvider<Web3Properties> web3PropertiesProvider;

    @Test
    void nonDataSourceBeanIsLeftUntouched() {
        var bean = new Object();
        assertThat(postProcessor().postProcessAfterInitialization(bean, "bean")).isSameAs(bean);
    }

    @Test
    void otherDataSourceBeanIsLeftUntouched() {
        assertThat(postProcessor().postProcessAfterInitialization(dataSource, "otherDataSource"))
                .isSameAs(dataSource);
    }

    @Test
    void noTimeoutOutsideContractCallContext() throws SQLException {
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        wrap().getConnection().prepareStatement("select 1");
        verify(connection).prepareStatement("select 1");
    }

    @Test
    void noTimeoutBeforeDeadline() throws SQLException {
        var wrapped = wrap();
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            prepareStatement(wrapped);
            return null;
        });
        verify(connection).prepareStatement("select 1");
    }

    @Test
    void timesOutPastDeadline() {
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        var wrapped = wrap();
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            assertThatThrownBy(() -> prepareStatement(wrapped))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
    }

    @Test
    void plainStatementTimesOutPastDeadline() throws SQLException {
        // given
        web3Properties.getApi().put(ApiEndpointName.CALL, apiProperties(Duration.ZERO));
        when(connection.createStatement()).thenReturn(statement);
        final var wrapped = wrap();

        // when, then — the deadline is checked when the SQL is executed, not when the statement is created
        ContractCallContext.run(context -> {
            context.setApi(ApiEndpointName.CALL);
            final var created = createStatement(wrapped);
            assertThatThrownBy(() -> created.executeQuery("select 1"))
                    .isInstanceOf(QueryTimeoutException.class)
                    .hasMessageContaining("Transaction timed out after");
            return null;
        });
        verify(statement, never()).executeQuery("select 1");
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

    private static ApiProperties apiProperties(final Duration timeout) {
        final var apiProperties = new ApiProperties();
        apiProperties.getResponse().setTimeout(timeout);
        return apiProperties;
    }

    private BeanPostProcessor postProcessor() {
        when(web3PropertiesProvider.getObject()).thenReturn(web3Properties);
        return QueryTimeoutConfiguration.queryTimeoutDataSourcePostProcessor(web3PropertiesProvider);
    }

    @SneakyThrows
    private DataSource wrap() {
        when(dataSource.getConnection()).thenReturn(connection);
        return (DataSource) postProcessor().postProcessAfterInitialization(dataSource, "dataSource");
    }

    @SneakyThrows
    private Statement createStatement(DataSource wrapped) {
        return wrapped.getConnection().createStatement();
    }

    @SneakyThrows
    private void prepareStatement(DataSource wrapped) {
        wrapped.getConnection().prepareStatement("select 1");
    }
}

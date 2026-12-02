// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.hiero.mirror.importer.db.DBProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
final class LoadBalanceConfigurationTest {

    private static final String NO_LOAD_BALANCE = "/* NO PGPOOL LOAD BALANCE */\n";
    private static final String SQL = "select 1";

    @Mock
    private Connection connection;

    @Mock
    private DataSource dataSource;

    private final DBProperties dbProperties = new DBProperties();

    @Mock
    private ObjectProvider<DBProperties> dbPropertiesProvider;

    @Mock
    private Statement statement;

    @Test
    void nonDataSourceBeanIsLeftUntouched() {
        dbProperties.setLoadBalance(false);
        final var bean = new Object();
        assertThat(postProcessor().postProcessAfterInitialization(bean, "bean")).isSameAs(bean);
    }

    @Test
    void notWrappedWhenLoadBalanceEnabled() {
        assertThat(postProcessor().postProcessAfterInitialization(dataSource, "dataSource"))
                .isSameAs(dataSource);
    }

    @Test
    void otherDataSourceBeanIsLeftUntouched() {
        dbProperties.setLoadBalance(false);
        assertThat(postProcessor().postProcessAfterInitialization(dataSource, "flywayDataSource"))
                .isSameAs(dataSource);
    }

    @Test
    void prefixPlainStatementWhenLoadBalanceDisabled() throws SQLException {
        dbProperties.setLoadBalance(false);
        when(connection.createStatement()).thenReturn(statement);
        wrap().getConnection().createStatement().executeQuery(SQL);
        verify(statement).executeQuery(NO_LOAD_BALANCE + SQL);
    }

    @Test
    void prefixPrepareCallWhenLoadBalanceDisabled() throws SQLException {
        dbProperties.setLoadBalance(false);
        wrap().getConnection().prepareCall(SQL);
        verify(connection).prepareCall(NO_LOAD_BALANCE + SQL);
    }

    @Test
    void prefixPreparedStatementWhenLoadBalanceDisabled() throws SQLException {
        dbProperties.setLoadBalance(false);
        wrap().getConnection().prepareStatement(SQL);
        verify(connection).prepareStatement(NO_LOAD_BALANCE + SQL);
    }

    private BeanPostProcessor postProcessor() {
        when(dbPropertiesProvider.getObject()).thenReturn(dbProperties);
        return LoadBalanceConfiguration.noLoadBalanceDataSourcePostProcessor(dbPropertiesProvider);
    }

    private DataSource wrap() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        final var wrapped = (DataSource) postProcessor().postProcessAfterInitialization(dataSource, "dataSource");
        assertThat(wrapped).isNotSameAs(dataSource);
        return wrapped;
    }
}

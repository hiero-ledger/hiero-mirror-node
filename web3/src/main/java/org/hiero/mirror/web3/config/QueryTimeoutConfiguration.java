// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.hiero.mirror.common.config.StatementInterceptingDataSource;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.support.PersistenceExceptionTranslator;

/**
 * Checks the per-API response timeout ({@link Web3Properties#getApi(ApiEndpointName)}) before acquiring a connection
 * and at the SQL entry points intercepted by {@link StatementInterceptingDataSource}. During a contract call,
 * an expired deadline aborts with a {@link QueryTimeoutException}. These checks do not interrupt connection acquisition
 * or SQL execution already in progress. Operations outside a {@link ContractCallContext} are unaffected. The
 * DataSource bean named {@code dataSource} is wrapped automatically; other DataSources must use {@link #withDeadline}.
 */
@Configuration(proxyBeanMethods = false)
@NullMarked
class QueryTimeoutConfiguration {

    private static final String DATA_SOURCE_BEAN_NAME = "dataSource";

    /** PostgreSQL {@code query_canceled}, raised for a statement timeout or a cancel request. */
    private static final String QUERY_CANCELED = "57014";

    /**
     * Records a cancelled statement. Spring Data JDBC repositories pass every exception through the persistence
     * exception translators in order. By then {@code JdbcTemplate} has translated the {@link SQLException} into a
     * {@code DataAccessException} that keeps it as a cause, so this translator reads the cause and translates nothing
     * itself.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    PersistenceExceptionTranslator queryCanceledRecorder() {
        return exception -> {
            if (ContractCallContext.isInitialized() && isQueryCanceled(exception)) {
                ContractCallContext.get().setQueryCanceled(true);
            }
            return null;
        };
    }

    // Static so the configuration class itself doesn't have to be instantiated before other BeanPostProcessors
    @Bean
    static BeanPostProcessor queryTimeoutDataSourcePostProcessor(final ObjectProvider<Web3Properties> web3Properties) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                if (bean instanceof DataSource dataSource && DATA_SOURCE_BEAN_NAME.equals(beanName)) {
                    return withDeadline(dataSource, web3Properties);
                }

                return bean;
            }
        };
    }

    private static boolean isQueryCanceled(final Throwable exception) {
        for (final var cause : ExceptionUtils.getThrowableList(exception)) {
            if (cause instanceof SQLException sqlException && QUERY_CANCELED.equals(sqlException.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    static DataSource withDeadline(final DataSource dataSource, final ObjectProvider<Web3Properties> web3Properties) {
        return new QueryTimeoutDataSource(dataSource, web3Properties);
    }

    private static final class QueryTimeoutDataSource extends StatementInterceptingDataSource {

        private final ObjectProvider<Web3Properties> web3PropertiesProvider;

        private QueryTimeoutDataSource(
                final DataSource targetDataSource, final ObjectProvider<Web3Properties> web3PropertiesProvider) {
            super(targetDataSource);
            this.web3PropertiesProvider = web3PropertiesProvider;
        }

        @Override
        public Connection getConnection() throws SQLException {
            checkDeadline();
            return super.getConnection();
        }

        @Override
        public Connection getConnection(final String username, final String password) throws SQLException {
            checkDeadline();
            return super.getConnection(username, password);
        }

        @Override
        protected String onSql(final String sql) {
            checkDeadline();
            return sql;
        }

        private void checkDeadline() {
            if (!ContractCallContext.isInitialized()) {
                return;
            }

            final var context = ContractCallContext.get();
            context.failIfTimedOut(web3PropertiesProvider
                    .getObject()
                    .getApi(context.getApi())
                    .getResponse()
                    .getTimeout());
        }
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.hiero.mirror.common.config.StatementInterceptingDataSource;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;

/**
 * Checks the per-API response timeout ({@link Web3Properties#getApi(ApiEndpointName)}) before acquiring a connection
 * and at the SQL entry points intercepted by {@link StatementInterceptingDataSource}. During a contract call,
 * an expired deadline aborts with a {@link QueryTimeoutException}. These checks do not interrupt connection acquisition
 * or SQL execution already in progress. Operations outside a {@link ContractCallContext} are unaffected. Only the
 * DataSource bean named {@code dataSource} is wrapped, so a primary DataSource registered under another name is not
 * checked.
 */
@Configuration(proxyBeanMethods = false)
@NullMarked
class QueryTimeoutConfiguration {

    private static final String DATA_SOURCE_BEAN_NAME = "dataSource";

    // Static so the configuration class itself doesn't have to be instantiated before other BeanPostProcessors
    @Bean
    static BeanPostProcessor queryTimeoutDataSourcePostProcessor(final ObjectProvider<Web3Properties> web3Properties) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                if (bean instanceof DataSource dataSource && DATA_SOURCE_BEAN_NAME.equals(beanName)) {
                    return new QueryTimeoutDataSource(dataSource, web3Properties);
                }

                return bean;
            }
        };
    }

    private static final class QueryTimeoutDataSource extends StatementInterceptingDataSource {

        private volatile @Nullable Web3Properties web3Properties;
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
            final long timeout = getWeb3Properties()
                    .getApi(context.getApi())
                    .getResponse()
                    .getTimeout()
                    .toMillis();
            final long elapsed = System.currentTimeMillis() - context.getStartTime();
            if (elapsed >= timeout) {
                throw new QueryTimeoutException("Transaction timed out after %s ms".formatted(elapsed));
            }
        }

        // Resolved lazily since the DataSource is post-processed before Web3Properties is available. Only the bean is
        // cached, not the timeout, as the timeout depends on the API endpoint of the current request
        private Web3Properties getWeb3Properties() {
            var properties = this.web3Properties;
            if (properties == null) {
                properties = web3PropertiesProvider.getObject();
                web3Properties = properties;
            }

            return properties;
        }
    }
}

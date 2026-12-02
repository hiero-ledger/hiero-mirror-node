// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.config;

import javax.sql.DataSource;
import org.hiero.mirror.common.config.StatementInterceptingDataSource;
import org.hiero.mirror.importer.db.DBProperties;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * https://www.pgpool.net/docs/latest/en/html/runtime-config-load-balancing.html pgpool disables load balancing for SQL
 * statements beginning with an arbitrary comment and sends them to the primary node. This is used to prevent the stale
 * read-after-write issue. When load balancing is disabled, the primary DataSource is wrapped so SQL passing through
 * the entry points intercepted by {@link StatementInterceptingDataSource} is prefixed with the comment. SQL issued
 * through unwrapped connections or vendor APIs is not intercepted. When load balancing is enabled, the DataSource
 * is left as is. The flyway DataSource is never wrapped. Only the DataSource bean named {@code dataSource} is wrapped,
 * so a primary DataSource registered under another name is not intercepted.
 */
@Configuration(proxyBeanMethods = false)
@NullMarked
class LoadBalanceConfiguration {

    private static final String DATA_SOURCE_BEAN_NAME = "dataSource";

    // Static so the configuration class itself doesn't have to be instantiated before other BeanPostProcessors.
    // DBProperties is resolved lazily so it isn't created at BeanPostProcessor registration time.
    @Bean
    static BeanPostProcessor noLoadBalanceDataSourcePostProcessor(final ObjectProvider<DBProperties> dbProperties) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                if (!(bean instanceof DataSource dataSource) || !DATA_SOURCE_BEAN_NAME.equals(beanName)) {
                    return bean;
                }

                if (dbProperties.getObject().isLoadBalance()) {
                    return bean;
                }

                return new NoLoadBalanceDataSource(dataSource);
            }
        };
    }

    private static final class NoLoadBalanceDataSource extends StatementInterceptingDataSource {

        private static final String NO_LOAD_BALANCE = "/* NO PGPOOL LOAD BALANCE */\n";

        private NoLoadBalanceDataSource(final DataSource targetDataSource) {
            super(targetDataSource);
        }

        @Override
        protected String onSql(final String sql) {
            return NO_LOAD_BALANCE + sql;
        }
    }
}

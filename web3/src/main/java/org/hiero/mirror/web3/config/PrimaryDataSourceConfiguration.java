// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.hiero.mirror.web3.Web3Properties;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Connects to the primary database host for reads that must not lag behind it, such as {@code record_file}, which the
 * REST API also reads from the primary. Without {@code hiero.mirror.web3.db.primary.host} those reads share the
 * main pool instead of opening a second one.
 */
@Configuration(proxyBeanMethods = false)
@NullMarked
final class PrimaryDataSourceConfiguration {

    static final String PRIMARY_DATA_SOURCE = "primaryDataSource";
    static final String PRIMARY_JDBC_CLIENT = "primaryJdbcClient";

    private static final String JDBC_PREFIX = "jdbc:";

    // Not a default candidate, so auto-configuration, JPA and the db health check keep using the main DataSource. A
    // conditional can't skip it, since native images evaluate conditions at build time, so it returns null instead,
    // which Spring registers as an empty bean.
    @Bean(name = PRIMARY_DATA_SOURCE, defaultCandidate = false)
    @Nullable
    HikariDataSource primaryDataSource(final DataSource dataSource, final PrimaryDataSourceProperties properties)
            throws SQLException {
        final var host = properties.getHost();
        if (StringUtils.isBlank(host)) {
            return null;
        }

        final var config = new HikariConfig();
        dataSource.unwrap(HikariDataSource.class).copyStateTo(config);
        config.setJdbcUrl(withHost(config.getJdbcUrl(), host));
        config.setMaximumPoolSize(properties.getMaximumPoolSize());
        config.setMinimumIdle(properties.getMinimumIdle());
        config.setPoolName("primary");
        return new HikariDataSource(config);
    }

    // The main DataSource already enforces the request deadline, so only the primary pool needs wrapping
    @Bean(name = PRIMARY_JDBC_CLIENT, defaultCandidate = false)
    JdbcClient primaryJdbcClient(
            final DataSource dataSource,
            @Qualifier(PRIMARY_DATA_SOURCE) final ObjectProvider<HikariDataSource> primaryDataSource,
            final ObjectProvider<Web3Properties> web3Properties) {
        final var primary = primaryDataSource.getIfAvailable();
        return JdbcClient.create(
                primary != null ? QueryTimeoutConfiguration.withDeadline(primary, web3Properties) : dataSource);
    }

    static String withHost(final String jdbcUrl, final String host) {
        final var uri = URI.create(Strings.CS.removeStart(jdbcUrl, JDBC_PREFIX));
        final var url = new StringBuilder(JDBC_PREFIX).append(uri.getScheme()).append("://");
        if (uri.getRawUserInfo() != null) {
            url.append(uri.getRawUserInfo()).append('@');
        }
        url.append(host.trim());
        if (uri.getPort() != -1) {
            url.append(':').append(uri.getPort());
        }
        url.append(uri.getRawPath());
        if (uri.getRawQuery() != null) {
            url.append('?').append(uri.getRawQuery());
        }
        return url.toString();
    }
}

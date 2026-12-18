// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.SQLException;
import java.util.Objects;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;

@RequiredArgsConstructor
final class PrimaryDataSourceConfigurationTest extends Web3IntegrationTest {

    private final PrimaryDataSourceConfiguration configuration = new PrimaryDataSourceConfiguration();
    private final DataSource dataSource;

    @Qualifier(PrimaryDataSourceConfiguration.PRIMARY_DATA_SOURCE)
    private final ObjectProvider<HikariDataSource> primaryDataSourceProvider;

    /**
     * Creates a separate primary pool that points at the test database's host, as when a primary host is configured.
     */
    static HikariDataSource createPrimaryDataSource(final DataSource dataSource) throws SQLException {
        return createPrimaryDataSource(dataSource, new PrimaryDataSourceProperties());
    }

    @Test
    void noPrimaryDataSourceBeanWithoutPrimaryHost() {
        assertThat(primaryDataSourceProvider.getIfAvailable()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void noPrimaryDataSourceWithoutPrimaryHost(final String host) throws SQLException {
        final var properties = new PrimaryDataSourceProperties();
        properties.setHost(host);
        assertThat(configuration.primaryDataSource(dataSource, properties)).isNull();
    }

    @Test
    void primaryDataSource() throws SQLException {
        final var main = dataSource.unwrap(HikariDataSource.class);

        try (final var primaryDataSource = createPrimaryDataSource(dataSource)) {
            assertThat(primaryDataSource).isNotSameAs(main);
            assertThat(primaryDataSource.getPoolName()).isEqualTo("primary");
            assertThat(primaryDataSource.getMaximumPoolSize()).isEqualTo(5);
            assertThat(primaryDataSource.getMinimumIdle()).isEqualTo(1);
            assertThat(primaryDataSource.getJdbcUrl()).isEqualTo(main.getJdbcUrl());
            assertThat(primaryDataSource.getUsername()).isEqualTo(main.getUsername());
            assertThat(primaryDataSource.getConnectionTimeout()).isEqualTo(main.getConnectionTimeout());
            assertThat(primaryDataSource.getDataSourceProperties()).isEqualTo(main.getDataSourceProperties());
            assertThat(primaryDataSource.getValidationTimeout()).isEqualTo(main.getValidationTimeout());

            try (final var connection = primaryDataSource.getConnection();
                    final var statement = connection.createStatement();
                    final var resultSet = statement.executeQuery("select 1")) {
                assertThat(resultSet.next()).isTrue();
            }
        }
    }

    @Test
    void primaryDataSourcePoolSize() throws SQLException {
        final var properties = new PrimaryDataSourceProperties();
        properties.setMaximumPoolSize(7);
        properties.setMinimumIdle(2);

        try (final var primaryDataSource = createPrimaryDataSource(dataSource, properties)) {
            assertThat(primaryDataSource.getMaximumPoolSize()).isEqualTo(7);
            assertThat(primaryDataSource.getMinimumIdle()).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            jdbc:postgresql://db:5432/mirror_node, primary, jdbc:postgresql://primary:5432/mirror_node
            jdbc:postgresql://db/mirror_node, primary, jdbc:postgresql://primary/mirror_node
            jdbc:postgresql://user@db:5432/mirror_node, primary, jdbc:postgresql://user@primary:5432/mirror_node
            jdbc:postgresql://db:5432/mirror_node?options=-c%20statement_timeout=2000, primary, jdbc:postgresql://primary:5432/mirror_node?options=-c%20statement_timeout=2000
            jdbc:postgresql://db:5432/mirror_node, ' primary ', jdbc:postgresql://primary:5432/mirror_node
            """)
    void withHost(final String jdbcUrl, final String host, final String expected) {
        assertThat(PrimaryDataSourceConfiguration.withHost(jdbcUrl, host)).isEqualTo(expected);
    }

    private static HikariDataSource createPrimaryDataSource(
            final DataSource dataSource, final PrimaryDataSourceProperties properties) throws SQLException {
        final var jdbcUrl = dataSource.unwrap(HikariDataSource.class).getJdbcUrl();
        properties.setHost(URI.create(StringUtils.removeStart(jdbcUrl, "jdbc:")).getHost());
        return Objects.requireNonNull(new PrimaryDataSourceConfiguration().primaryDataSource(dataSource, properties));
    }
}

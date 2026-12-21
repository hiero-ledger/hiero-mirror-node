// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.config.AddressBookEntryEndpointCallback;
import org.hiero.mirror.common.config.CommonRuntimeHints;
import org.hiero.mirror.common.converter.ByteArrayArrayToJdbcValueConverter;
import org.hiero.mirror.common.converter.ByteArrayArrayToMaxCustomFeesHolderConverter;
import org.hiero.mirror.common.converter.EntityIdToLongConverter;
import org.hiero.mirror.common.converter.IntegerToOrdinalEnumConverter;
import org.hiero.mirror.common.converter.JsonbToObjectConverter;
import org.hiero.mirror.common.converter.LongToEntityIdConverter;
import org.hiero.mirror.common.converter.MaxCustomFeesHolderToJdbcValueConverter;
import org.hiero.mirror.common.converter.NativeEnumJdbcConverter;
import org.hiero.mirror.common.converter.ObjectToJsonbConverter;
import org.hiero.mirror.common.converter.OrdinalEnumToIntegerConverter;
import org.hiero.mirror.common.converter.PGobjectToRangeReadingConverter;
import org.hiero.mirror.common.converter.RangeToPGobjectWritingConverter;
import org.hiero.mirror.common.domain.SystemEntity;
import org.hiero.mirror.common.repository.AssignedIdDataAccessStrategy;
import org.hiero.mirror.common.util.DatabaseWaiter;
import org.hiero.mirror.common.util.SpelHelper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.DefaultJdbcTypeFactory;
import org.springframework.data.jdbc.core.convert.IdGeneratingEntityCallback;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.convert.JdbcCustomConversions;
import org.springframework.data.jdbc.core.convert.QueryMappingConfiguration;
import org.springframework.data.jdbc.core.convert.RelationResolver;
import org.springframework.data.jdbc.core.dialect.JdbcDialect;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.springframework.data.jdbc.repository.config.JdbcConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConfigurationPropertiesScan("org.hiero.mirror")
@EnableConfigurationProperties(CommonProperties.class)
@ImportRuntimeHints(CommonRuntimeHints.class)
@RequiredArgsConstructor
public final class CommonConfiguration extends AbstractJdbcConfiguration {

    private final ObjectProvider<DataSource> dataSourceProvider;

    @Bean
    SystemEntity systemEntity(CommonProperties commonProperties) {
        return new SystemEntity(commonProperties);
    }

    @Bean
    DatabaseWaiter dbWaiter(CommonProperties commonProperties) {
        return new DatabaseWaiter(commonProperties);
    }

    @Bean("spelHelper")
    SpelHelper spelHelper() {
        return new SpelHelper();
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    HikariConfig hikariConfig() {
        return new HikariConfig();
    }

    @Bean
    @ConditionalOnMissingBean(DataSource.class)
    @Lazy
    DataSource dataSource(
            DataSourceProperties dataSourceProperties,
            HikariConfig hikariConfig,
            DatabaseWaiter databaseWaiter,
            ObjectProvider<JdbcConnectionDetails> detailsProvider) {

        var jdbcUrl = dataSourceProperties.determineUrl();
        var username = dataSourceProperties.determineUsername();
        var password = dataSourceProperties.determinePassword();

        final var connectionDetails = detailsProvider.getIfAvailable();
        if (connectionDetails != null) {
            jdbcUrl = connectionDetails.getJdbcUrl();
            username = connectionDetails.getUsername();
            password = connectionDetails.getPassword();
        }

        databaseWaiter.waitForDatabase(jdbcUrl, username, password);

        final var config = new HikariConfig();
        hikariConfig.copyStateTo(config);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);

        return new HikariDataSource(config);
    }

    // Pinned so the dialect never has to be resolved from a live connection through the NamedParameterJdbcTemplate
    // bean, which Boot orders after flywayInitializer - repositories would otherwise be unusable from flyway Java
    // migrations. Only PostgreSQL is supported.
    @Bean
    @Override
    public JdbcDialect jdbcDialect(@Lazy NamedParameterJdbcOperations operations) {
        return JdbcPostgresDialect.INSTANCE;
    }

    // Like jdbcDialect above, the converter and data access strategy are built on the DataSource directly instead of
    // the flyway-ordered NamedParameterJdbcTemplate bean (kept @Lazy and unused). Flyway Java migrations such as
    // ErrataMigration resolve repository-backed beans while migrating, so any dependency from the repository chain
    // (repositories -> jdbcAggregateTemplate -> jdbcConverter/dataAccessStrategy) on that bean is a circular
    // dependency that prevents the context from starting.
    @Bean
    @Override
    public JdbcConverter jdbcConverter(
            JdbcMappingContext mappingContext,
            @Lazy NamedParameterJdbcOperations operations,
            @Lazy RelationResolver relationResolver,
            JdbcCustomConversions conversions,
            JdbcDialect dialect) {
        // Mirrors JdbcConfiguration.createConverter but returns a NativeEnumJdbcConverter so null values for native
        // enum columns bind as OTHER instead of VARCHAR (see NativeEnumJdbcConverter).
        final var jdbcOperations = internalJdbcOperations();
        final var typeFactory =
                new DefaultJdbcTypeFactory(jdbcOperations.getJdbcOperations(), JdbcDialect.getArraySupport(dialect));
        // AddressBookEntry.serviceEndpoints is loaded once per address book by AddressBookEntryEndpointCallback instead
        final var converter = new NativeEnumJdbcConverter(
                mappingContext,
                AddressBookEntryEndpointCallback.relationResolver(relationResolver),
                conversions,
                typeFactory);
        if (jdbcOperations.getJdbcOperations() instanceof JdbcTemplate jdbcTemplate) {
            converter.setExceptionTranslator(jdbcTemplate.getExceptionTranslator());
        }
        return converter;
    }

    @Bean
    @Override
    public IdGeneratingEntityCallback idGeneratingBeforeSaveCallback(
            JdbcMappingContext mappingContext, @Lazy NamedParameterJdbcOperations operations, JdbcDialect dialect) {
        return new IdGeneratingEntityCallback(mappingContext, dialect, internalJdbcOperations());
    }

    // Loads AddressBookEntry.serviceEndpoints once per address book, since @MappedCollection cannot scope them to
    // node_id
    @Bean
    AddressBookEntryEndpointCallback addressBookEntryEndpointCallback(DataAccessStrategy dataAccessStrategy) {
        return new AddressBookEntryEndpointCallback(dataAccessStrategy);
    }

    // Loads the endpoints of an AddressBookEntry loaded on its own rather than within its AddressBook
    @Bean
    AddressBookEntryEndpointCallback.EntryCallback addressBookEntryEndpointEntryCallback(
            DataAccessStrategy dataAccessStrategy) {
        return new AddressBookEntryEndpointCallback.EntryCallback(dataAccessStrategy);
    }

    // Wrapped so inserts always provide the assigned id, even a primitive zero that Spring Data JDBC would otherwise
    // treat as database-generated and omit from the insert statement.
    @Bean
    @Override
    public DataAccessStrategy dataAccessStrategyBean(
            @Lazy NamedParameterJdbcOperations operations,
            JdbcConverter jdbcConverter,
            JdbcMappingContext context,
            JdbcDialect dialect) {
        return new AssignedIdDataAccessStrategy(
                JdbcConfiguration.createDataAccessStrategy(
                        internalJdbcOperations(), jdbcConverter, QueryMappingConfiguration.EMPTY, dialect),
                context,
                jdbcConverter,
                internalJdbcOperations(),
                dialect);
    }

    private NamedParameterJdbcOperations internalJdbcOperations() {
        return new NamedParameterJdbcTemplate(dataSourceProvider.getObject());
    }

    @Override
    protected List<?> userConverters() {
        return List.of(
                new ByteArrayArrayToJdbcValueConverter(),
                new ByteArrayArrayToMaxCustomFeesHolderConverter(),
                new EntityIdToLongConverter(),
                new IntegerToOrdinalEnumConverter(),
                new JsonbToObjectConverter(),
                new LongToEntityIdConverter(),
                new MaxCustomFeesHolderToJdbcValueConverter(),
                new ObjectToJsonbConverter(),
                new OrdinalEnumToIntegerConverter(),
                new PGobjectToRangeReadingConverter(),
                new RangeToPGobjectWritingConverter());
    }
}

// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.repository;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.DelegatingDataAccessStrategy;
import org.springframework.data.jdbc.core.convert.Identifier;
import org.springframework.data.jdbc.core.convert.InsertSubject;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.relational.core.conversion.IdValueSource;
import org.springframework.data.relational.core.dialect.Dialect;
import org.springframework.data.relational.core.mapping.RelationalMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.sql.IdentifierProcessing;
import org.springframework.data.relational.core.sql.SqlIdentifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;

/**
 * Preserves the JPA assigned-id insert semantics the code base was written against: Spring Data JDBC treats a
 * primitive id of zero as absent, omits the id column from the insert and expects the database to generate it. No
 * mirror node table generates ids, so any present id value (including zero) is inserted as provided.
 *
 * <p>Also restores the JPA update semantics for aggregates with an embedded composite id. Spring Data JDBC does not
 * recognize the embedded id columns as identifier columns, so it leaks them into the UPDATE SET clause. That is
 * unnecessary and, on Citus, illegal because the id column is the distribution column and cannot be modified. Marking
 * the embedded columns {@code @InsertOnlyProperty} keeps them out of SET but also nulls their WHERE binding, turning
 * every update into a silent no-op. Instead the UPDATE is generated here with the id columns in the WHERE clause and
 * out of SET, matching the prior JPA behavior.
 */
public class AssignedIdDataAccessStrategy extends DelegatingDataAccessStrategy {

    private final JdbcConverter converter;
    private final IdentifierProcessing identifierProcessing;
    private final RelationalMappingContext mappingContext;
    private final NamedParameterJdbcOperations operations;

    public AssignedIdDataAccessStrategy(
            DataAccessStrategy delegate,
            RelationalMappingContext mappingContext,
            JdbcConverter converter,
            NamedParameterJdbcOperations operations,
            Dialect dialect) {
        super(delegate);
        this.mappingContext = mappingContext;
        this.converter = converter;
        this.operations = operations;
        this.identifierProcessing = dialect.getIdentifierProcessing();
    }

    @Override
    public <T> Object insert(T objectToSave, Class<T> domainType, Identifier identifier, IdValueSource idValueSource) {
        final var id = assignedId(objectToSave, assignedIdEntity(domainType, idValueSource));
        if (id == null) {
            return super.insert(objectToSave, domainType, identifier, idValueSource);
        }

        super.insert(objectToSave, domainType, identifier, IdValueSource.PROVIDED);
        return id;
    }

    @Override
    public <T> Object[] insert(
            List<InsertSubject<T>> insertSubjects, Class<T> domainType, IdValueSource idValueSource) {
        final var entity = assignedIdEntity(domainType, idValueSource);
        if (entity == null || insertSubjects.isEmpty()) {
            return super.insert(insertSubjects, domainType, idValueSource);
        }

        final var ids = new Object[insertSubjects.size()];
        int index = 0;
        for (final var subject : insertSubjects) {
            final var id = assignedId(subject.getInstance(), entity);
            if (id == null) {
                return super.insert(insertSubjects, domainType, idValueSource);
            }
            ids[index++] = id;
        }

        super.insert(insertSubjects, domainType, IdValueSource.PROVIDED);
        return ids;
    }

    // TODO: retest whether this override is still needed after upgrading spring-data-relational
    // (https://github.com/spring-projects/spring-data-relational/issues/2338). As of 4.2.0, super.update() still emits
    // the embedded id columns in the UPDATE SET clause, which Citus rejects for the distribution column ("modifying the
    // partition value of rows is not allowed"). To verify: delegate to super.update() and run
    // TokenAccountRepositoryTest.saveUpdatesExisting on the v2 profile with --rerun, since the build cache doesn't key
    // on SPRING_PROFILES_ACTIVE.
    @Override
    public <S> boolean update(S instance, Class<S> domainType) {
        final var entity = mappingContext.getRequiredPersistentEntity(domainType);
        final var idProperty = entity.getIdProperty();
        if (idProperty == null || !idProperty.isEmbedded()) {
            return super.update(instance, domainType);
        }

        final var accessor = entity.getPropertyAccessor(instance);
        final var parameters = new MapSqlParameterSource();

        final var setClauses = new ArrayList<String>();
        for (final var property : entity) {
            if (entity.isIdProperty(property) || !property.isWritable() || property.isInsertOnly()) {
                continue;
            }
            // Fail instead of silently not writing the columns of a non-id embedded value, or of a property mapped as a
            // related entity, such as a complex type without a write converter
            if (property.isEmbedded() || property.isEntity()) {
                throw new UnsupportedOperationException("Unable to update %s property %s of %s"
                        .formatted(property.isEmbedded() ? "embedded" : "entity", property.getName(), domainType));
            }
            final var column = property.getColumnName();
            addParameter(parameters, column, property, accessor.getProperty(property));
            setClauses.add(assignment(column));
        }

        // Every non-id column is insert-only, so the existing row has nothing to update
        if (setClauses.isEmpty()) {
            return true;
        }

        final var idEntity = mappingContext.getRequiredPersistentEntity(idProperty.getTypeInformation());
        final var idAccessor = idEntity.getPropertyAccessor(accessor.getProperty(idProperty));
        final var whereClauses = new ArrayList<String>();
        for (final var idColumn : idEntity) {
            final var column = idColumn.getColumnName();
            addParameter(parameters, column, idColumn, idAccessor.getProperty(idColumn));
            whereClauses.add(assignment(column));
        }

        final var sql = "update " + entity.getQualifiedTableName().toSql(identifierProcessing) + " set "
                + String.join(", ", setClauses) + " where " + String.join(" and ", whereClauses);
        return operations.update(sql, parameters) != 0;
    }

    private void addParameter(
            MapSqlParameterSource parameters,
            SqlIdentifier column,
            RelationalPersistentProperty property,
            Object value) {
        final var jdbcValue = converter.writeJdbcValue(
                value, converter.getColumnType(property), converter.getTargetSqlType(property));
        final var sqlType = jdbcValue.getJdbcType();
        if (sqlType == null) {
            parameters.addValue(column.getReference(), jdbcValue.getValue());
        } else {
            parameters.addValue(column.getReference(), jdbcValue.getValue(), sqlType.getVendorTypeNumber());
        }
    }

    private @Nullable Object assignedId(Object instance, @Nullable RelationalPersistentEntity<?> entity) {
        return entity == null ? null : entity.getIdentifierAccessor(instance).getIdentifier();
    }

    private @Nullable RelationalPersistentEntity<?> assignedIdEntity(Class<?> domainType, IdValueSource idValueSource) {
        if (idValueSource != IdValueSource.GENERATED) {
            return null;
        }

        final var entity = mappingContext.getRequiredPersistentEntity(domainType);
        return entity.hasIdProperty() ? entity : null;
    }

    private String assignment(SqlIdentifier column) {
        return column.toSql(identifierProcessing) + " = :" + column.getReference();
    }
}

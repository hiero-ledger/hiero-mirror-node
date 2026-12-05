// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.JDBCType;
import java.sql.SQLType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;

/**
 * Guards the hand-maintained list of enums in OrdinalEnumJdbcConverters against the schema: an enum in an integer
 * column must be in the list to be written and read as its ordinal, like the previous {@code @Enumerated(ORDINAL)}
 * mapping, and any other enum column is a native PostgreSQL enum.
 */
@RequiredArgsConstructor
final class EnumColumnMappingTest extends ImporterIntegrationTest {

    private static final String COLUMN_TYPES_SQL = """
            select table_name, column_name, data_type
            from information_schema.columns
            where table_schema = current_schema()
            """;
    private static final Set<String> INTEGER_TYPES = Set.of("bigint", "integer", "smallint");

    private final JdbcConverter jdbcConverter;
    private final JdbcMappingContext jdbcMappingContext;

    @Test
    void bindsEnumsWithTheirColumnType() {
        final var columnTypes = new HashMap<String, String>();
        jdbcOperations.query(COLUMN_TYPES_SQL, rs -> {
            columnTypes.put(rs.getString("table_name") + "." + rs.getString("column_name"), rs.getString("data_type"));
        });

        final var checkedTypes = new HashSet<SQLType>();
        final var mismatches = new ArrayList<String>();
        for (final var entity : jdbcMappingContext.getPersistentEntities()) {
            checkEnums(entity, entity.getTableName().getReference(), "", columnTypes, checkedTypes, mismatches);
        }

        assertThat(mismatches).isEmpty();
        assertThat(checkedTypes).containsExactlyInAnyOrder(JDBCType.OTHER, JDBCType.SMALLINT);
    }

    private void checkEnums(
            final RelationalPersistentEntity<?> entity,
            final String table,
            final String columnPrefix,
            final Map<String, String> columnTypes,
            final Set<SQLType> checkedTypes,
            final List<String> mismatches) {
        for (final var property : entity) {
            if (property.isEmbedded()) {
                final var embedded = jdbcMappingContext.getRequiredPersistentEntity(property);
                final var prefix = columnPrefix + property.getEmbeddedPrefix();
                checkEnums(embedded, table, prefix, columnTypes, checkedTypes, mismatches);
                continue;
            }

            if (!property.getActualType().isEnum()) {
                continue;
            }

            final var column =
                    table + "." + columnPrefix + property.getColumnName().getReference();
            final var columnType = columnTypes.get(column);
            // Not a column of a table, such as an embedded id class registered as an entity of its own
            if (columnType == null) {
                continue;
            }

            final var expected = INTEGER_TYPES.contains(columnType) ? JDBCType.SMALLINT : JDBCType.OTHER;
            final var actual = jdbcConverter.getTargetSqlType(property);
            checkedTypes.add(actual);
            if (actual != expected) {
                mismatches.add("%s (%s, %s) binds as %s"
                        .formatted(column, columnType, property.getActualType().getSimpleName(), actual));
            }
        }
    }
}

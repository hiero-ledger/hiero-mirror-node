// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class StatementInterceptingDataSourceTest {

    private static final String PREFIX = "/* intercepted */ ";
    private static final String SQL = "select 1";

    @Mock
    private Connection connection;

    @Mock
    private DataSource dataSource;

    @Mock
    private Statement statement;

    @Test
    void doesNotInterceptStatementMethodsWithoutSql() throws SQLException {
        // given
        final var wrapper = wrap();
        when(connection.createStatement()).thenReturn(statement);
        final var wrapped = wrapper.getConnection().createStatement();

        // when
        wrapped.setFetchSize(10);
        wrapped.executeBatch();
        wrapped.close();

        // then
        verify(statement).setFetchSize(10);
        verify(statement).executeBatch();
        verify(statement).close();
        assertThat(wrapper.intercepted).isEmpty();
    }

    @Test
    void interceptsCallableStatements() throws SQLException {
        final var wrapper = wrap();
        final var wrapped = wrapper.getConnection();

        wrapped.prepareCall(SQL);
        wrapped.prepareCall(SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        wrapped.prepareCall(
                SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT);

        verify(connection).prepareCall(PREFIX + SQL);
        verify(connection).prepareCall(PREFIX + SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(connection)
                .prepareCall(
                        PREFIX + SQL,
                        ResultSet.TYPE_FORWARD_ONLY,
                        ResultSet.CONCUR_READ_ONLY,
                        ResultSet.CLOSE_CURSORS_AT_COMMIT);
        assertThat(wrapper.intercepted).containsExactly(SQL, SQL, SQL);
    }

    @Test
    void interceptsConnectionsWithCredentials() throws SQLException {
        when(dataSource.getConnection("user", "password")).thenReturn(connection);
        new TestDataSource(dataSource).getConnection("user", "password").prepareStatement(SQL);

        verify(dataSource).getConnection("user", "password");
        verify(connection).prepareStatement(PREFIX + SQL);
    }

    @Test
    void interceptsPlainStatementExecution() throws SQLException {
        // given
        final var wrapper = wrap();
        when(connection.createStatement()).thenReturn(statement);
        final var wrapped = wrapper.getConnection().createStatement();

        // when
        wrapped.execute(SQL);
        wrapped.execute(SQL, Statement.RETURN_GENERATED_KEYS);
        wrapped.execute(SQL, new int[] {1});
        wrapped.execute(SQL, new String[] {"id"});
        wrapped.executeQuery(SQL);
        wrapped.executeUpdate(SQL);
        wrapped.executeUpdate(SQL, Statement.RETURN_GENERATED_KEYS);
        wrapped.executeUpdate(SQL, new int[] {1});
        wrapped.executeUpdate(SQL, new String[] {"id"});
        wrapped.executeLargeUpdate(SQL);
        wrapped.executeLargeUpdate(SQL, Statement.RETURN_GENERATED_KEYS);
        wrapped.executeLargeUpdate(SQL, new int[] {1});
        wrapped.executeLargeUpdate(SQL, new String[] {"id"});
        wrapped.addBatch(SQL);

        // then
        verify(statement).execute(PREFIX + SQL);
        verify(statement).execute(PREFIX + SQL, Statement.RETURN_GENERATED_KEYS);
        verify(statement).execute(PREFIX + SQL, new int[] {1});
        verify(statement).execute(PREFIX + SQL, new String[] {"id"});
        verify(statement).executeQuery(PREFIX + SQL);
        verify(statement).executeUpdate(PREFIX + SQL);
        verify(statement).executeUpdate(PREFIX + SQL, Statement.RETURN_GENERATED_KEYS);
        verify(statement).executeUpdate(PREFIX + SQL, new int[] {1});
        verify(statement).executeUpdate(PREFIX + SQL, new String[] {"id"});
        verify(statement).executeLargeUpdate(PREFIX + SQL);
        verify(statement).executeLargeUpdate(PREFIX + SQL, Statement.RETURN_GENERATED_KEYS);
        verify(statement).executeLargeUpdate(PREFIX + SQL, new int[] {1});
        verify(statement).executeLargeUpdate(PREFIX + SQL, new String[] {"id"});
        verify(statement).addBatch(PREFIX + SQL);
        assertThat(wrapper.intercepted).hasSize(14).containsOnly(SQL);
    }

    @Test
    void interceptsPreparedStatementOverloads() throws SQLException {
        final var wrapper = wrap();
        final var wrapped = wrapper.getConnection();

        wrapped.prepareStatement(SQL);
        wrapped.prepareStatement(SQL, Statement.RETURN_GENERATED_KEYS);
        wrapped.prepareStatement(SQL, new int[] {1});
        wrapped.prepareStatement(SQL, new String[] {"id"});
        wrapped.prepareStatement(SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        wrapped.prepareStatement(
                SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT);

        verify(connection).prepareStatement(PREFIX + SQL);
        verify(connection).prepareStatement(PREFIX + SQL, Statement.RETURN_GENERATED_KEYS);
        verify(connection).prepareStatement(PREFIX + SQL, new int[] {1});
        verify(connection).prepareStatement(PREFIX + SQL, new String[] {"id"});
        verify(connection).prepareStatement(PREFIX + SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(connection)
                .prepareStatement(
                        PREFIX + SQL,
                        ResultSet.TYPE_FORWARD_ONLY,
                        ResultSet.CONCUR_READ_ONLY,
                        ResultSet.CLOSE_CURSORS_AT_COMMIT);
        assertThat(wrapper.intercepted).containsExactly(SQL, SQL, SQL, SQL, SQL, SQL);
    }

    @Test
    void preservesConnectionLifecycleAndUnwrapping() throws SQLException {
        // given
        final var wrapper = wrap();
        final var wrapped = wrapper.getConnection();
        when(connection.unwrap(Connection.class)).thenReturn(connection);
        when(connection.isWrapperFor(Connection.class)).thenReturn(true);

        // when, then
        assertThat(wrapped.unwrap(Connection.class)).isSameAs(connection);
        assertThat(wrapped.isWrapperFor(Connection.class)).isTrue();
        wrapped.setAutoCommit(false);
        wrapped.commit();
        wrapped.rollback();
        wrapped.close();

        verify(connection).setAutoCommit(false);
        verify(connection).commit();
        verify(connection).rollback();
        verify(connection).close();
        assertThat(wrapper.intercepted).isEmpty();
    }

    @Test
    void propagatesOriginalJdbcException() throws SQLException {
        final var wrapped = wrap().getConnection();
        final var failure = new SQLException("Query failed", "42000");
        when(connection.prepareStatement(PREFIX + SQL)).thenThrow(failure);

        assertThatThrownBy(() -> wrapped.prepareStatement(SQL)).isSameAs(failure);
    }

    @Test
    void propagatesOriginalStatementException() throws SQLException {
        // given
        final var wrapper = wrap();
        when(connection.createStatement()).thenReturn(statement);
        final var wrapped = wrapper.getConnection().createStatement();
        final var failure = new SQLException("Query failed", "42000");
        when(statement.executeQuery(PREFIX + SQL)).thenThrow(failure);

        // when, then
        assertThatThrownBy(() -> wrapped.executeQuery(SQL)).isSameAs(failure);
    }

    @Test
    void wrappersUseIdentityEquality() throws SQLException {
        // given
        final var wrapper = wrap();
        when(connection.createStatement()).thenReturn(statement);
        final var wrappedConnection = wrapper.getConnection();
        final var wrappedStatement = wrappedConnection.createStatement();

        // then
        assertThat(wrappedConnection).isEqualTo(wrappedConnection).isNotEqualTo(connection);
        assertThat(wrappedConnection.hashCode()).isEqualTo(System.identityHashCode(wrappedConnection));
        assertThat(wrappedStatement).isEqualTo(wrappedStatement).isNotEqualTo(statement);
        assertThat(wrappedStatement.hashCode()).isEqualTo(System.identityHashCode(wrappedStatement));
    }

    @Test
    void wrapsStatementsFromCreateStatementOverloads() throws SQLException {
        final var wrapper = wrap();
        when(connection.createStatement()).thenReturn(statement);
        when(connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY))
                .thenReturn(statement);
        when(connection.createStatement(
                        ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT))
                .thenReturn(statement);

        wrapper.getConnection().createStatement().executeQuery(SQL);
        wrapper.getConnection()
                .createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
                .executeQuery(SQL);
        wrapper.getConnection()
                .createStatement(
                        ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT)
                .executeQuery(SQL);

        verify(statement, times(3)).executeQuery(PREFIX + SQL);
        assertThat(wrapper.intercepted).containsExactly(SQL, SQL, SQL);
    }

    private TestDataSource wrap() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        return new TestDataSource(dataSource);
    }

    private static final class TestDataSource extends StatementInterceptingDataSource {

        private final List<String> intercepted = new ArrayList<>();

        private TestDataSource(final DataSource dataSource) {
            super(dataSource);
        }

        @Override
        protected String onSql(final String sql) {
            intercepted.add(sql);
            return PREFIX + sql;
        }
    }
}

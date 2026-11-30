// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import javax.sql.DataSource;
import org.jspecify.annotations.NullMarked;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * A {@link DelegatingDataSource} that intercepts the SQL of every statement executed on the connections it hands out,
 * whichever component (Hibernate, JdbcTemplate, etc.) issues it. Connections are wrapped in a dynamic proxy that passes
 * the SQL of {@code prepareStatement} and {@code prepareCall} through {@link #onSql(String)}. The plain
 * {@link Statement}s returned by {@code createStatement} are wrapped too, so the SQL given to their {@code execute*}
 * and {@code addBatch} methods is intercepted as well. Subclasses use the hook to enforce a deadline, rewrite the SQL,
 * etc.
 */
@NullMarked
public abstract class StatementInterceptingDataSource extends DelegatingDataSource {

    private static final Set<String> CONNECTION_SQL_METHODS = Set.of("prepareCall", "prepareStatement");
    private static final String CREATE_STATEMENT = "createStatement";
    private static final Set<String> STATEMENT_SQL_METHODS =
            Set.of("addBatch", "execute", "executeLargeUpdate", "executeQuery", "executeUpdate");

    protected StatementInterceptingDataSource(final DataSource targetDataSource) {
        super(targetDataSource);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return proxy(Connection.class, super.getConnection(), CONNECTION_SQL_METHODS);
    }

    @Override
    public Connection getConnection(final String username, final String password) throws SQLException {
        return proxy(Connection.class, super.getConnection(username, password), CONNECTION_SQL_METHODS);
    }

    /**
     * Invoked with the SQL of each statement before it's handed to the driver.
     *
     * @param sql the SQL about to be prepared or executed
     * @return the SQL to use instead, or the given SQL to leave it unchanged
     */
    protected abstract String onSql(String sql);

    private <T> T proxy(final Class<T> type, final T target, final Set<String> sqlMethods) {
        final var proxy =
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {type}, (p, method, args) -> {
                    final var name = method.getName();

                    // Compare and hash by identity, since delegating to the target would never equal the proxy
                    if ("equals".equals(name) && method.getParameterCount() == 1) {
                        return args != null && p == args[0];
                    }

                    if ("hashCode".equals(name) && method.getParameterCount() == 0) {
                        return System.identityHashCode(p);
                    }

                    if (sqlMethods.contains(name) && args != null && args.length > 0 && args[0] instanceof String sql) {
                        args[0] = onSql(sql);
                    }

                    final Object result;
                    try {
                        result = method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getTargetException();
                    }

                    if (CREATE_STATEMENT.equals(name) && result instanceof Statement statement) {
                        return proxy(Statement.class, statement, STATEMENT_SQL_METHODS);
                    }

                    return result;
                });

        return type.cast(proxy);
    }
}

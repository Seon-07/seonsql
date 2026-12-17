package com.seonsql.jdbc;

import com.seonsql.engine.QueryExecutor;
import com.seonsql.engine.QueryResult;
import com.seonsql.engine.SeonDatabase;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.sql.SqlParser;
import com.seonsql.sql.ast.Statement;
import com.seonsql.tx.Transaction;
import com.seonsql.type.Value;

import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Struct;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

public final class SeonConnection implements Connection {
    /** Result shape a JDBC execute method accepts; checked before the statement runs. */
    enum Expect {
        ANY, QUERY, UPDATE
    }

    private final SeonDatabase database;
    private final QueryExecutor queryExecutor;
    private final String url;
    private final boolean h2CompatMode;
    private final Set<SeonStatement> openStatements = Collections.newSetFromMap(new WeakHashMap<>());
    private boolean autoCommit = true;
    private boolean readOnly = false;
    private volatile boolean closed = false;
    private boolean released = false;
    private int holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT;
    private Transaction activeTx;
    private boolean explicitBegin = false;

    public SeonConnection(SeonDatabase database, String url, boolean h2CompatMode) {
        this.database = database;
        this.queryExecutor = new QueryExecutor(database);
        this.url = SeonDriver.redactUrl(url);
        this.h2CompatMode = h2CompatMode;
    }

    public SeonDatabase getDatabase() {
        return database;
    }

    public String getUrl() {
        return url;
    }

    public boolean isH2CompatMode() {
        return h2CompatMode;
    }

    synchronized QueryResult executeSql(String sql, List<Value> params, Expect expect) throws SQLException {
        ensureOpen();
        try {
            Statement parsed = SqlParser.parse(sql);
            boolean producesRows = parsed instanceof Statement.SelectStmt;
            // SET/SHOW through executeQuery returned an empty result before the type check; tools still rely on it
            if (expect == Expect.QUERY && parsed instanceof Statement.NoOpStmt) {
                return QueryResult.ofResultSet(List.of(), List.of());
            }
            if (expect == Expect.QUERY && !producesRows) {
                throw SeonSqlException.toSQLException("executeQuery requires a statement that returns a result set",
                        SqlState.WRONG_STATEMENT_TYPE);
            }
            if (expect == Expect.UPDATE && producesRows) {
                throw SeonSqlException.toSQLException("executeUpdate and executeBatch do not accept a query",
                        SqlState.WRONG_STATEMENT_TYPE);
            }
            if (parsed instanceof Statement.TransactionStmt txStmt) {
                switch (txStmt.action()) {
                    case BEGIN -> {
                        if (activeTx == null || !activeTx.isActive()) {
                            activeTx = database.beginTransaction();
                        }
                        explicitBegin = true;
                    }
                    case COMMIT -> {
                        try {
                            if (activeTx != null && activeTx.isActive()) {
                                database.commit(activeTx);
                            }
                        } finally {
                            activeTx = null;
                            explicitBegin = false;
                        }
                    }
                    case ROLLBACK -> {
                        try {
                            if (activeTx != null && activeTx.isActive()) {
                                database.rollback(activeTx);
                            }
                        } finally {
                            activeTx = null;
                            explicitBegin = false;
                        }
                    }
                }
                return QueryResult.ofUpdate(0);
            }

            if (autoCommit && !explicitBegin) {
                Transaction tx = database.beginTransaction();
                try {
                    QueryResult res = runStatement(parsed, tx, params);
                    database.commit(tx);
                    return res;
                } catch (Throwable t) {
                    try {
                        database.rollback(tx);
                    } catch (RuntimeException rollbackFailure) {
                        t.addSuppressed(rollbackFailure);
                    }
                    throw t;
                }
            } else {
                if (activeTx == null || !activeTx.isActive()) {
                    activeTx = database.beginTransaction();
                }
                return runStatement(parsed, activeTx, params);
            }
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    /** Deep expression trees (long flat operator chains) overflow in evaluation; commit-time Errors still propagate. */
    private QueryResult runStatement(Statement parsed, Transaction tx, List<Value> params) {
        try {
            return queryExecutor.execute(parsed, tx, params == null ? Collections.emptyList() : params);
        } catch (StackOverflowError e) {
            throw new SeonSqlException(SqlState.STATEMENT_TOO_COMPLEX, "Statement too deeply nested", e);
        }
    }

    void ensureOpen() throws SQLException {
        if (closed) {
            throw SeonSqlException.toSQLException("Connection is closed", SqlState.CONNECTION_CLOSED);
        }
    }

    private synchronized <T extends SeonStatement> T track(T statement) throws SQLException {
        ensureOpen();
        openStatements.add(statement);
        return statement;
    }

    synchronized void untrack(SeonStatement statement) {
        openStatements.remove(statement);
    }

    @Override
    public java.sql.Statement createStatement() throws SQLException {
        return track(new SeonStatement(this));
    }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        return createStatement();
    }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        return createStatement();
    }

    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        ensureOpen();
        return track(new SeonPreparedStatement(this, sql));
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        return prepareStatement(sql);
    }

    @Override
    public CallableStatement prepareCall(String sql) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public String nativeSQL(String sql) {
        return sql;
    }

    @Override
    public synchronized void setAutoCommit(boolean autoCommit) throws SQLException {
        ensureOpen();
        if (this.autoCommit != autoCommit) {
            if (autoCommit && activeTx != null && activeTx.isActive()) {
                try {
                    database.commit(activeTx);
                } catch (RuntimeException e) {
                    throw SeonSqlException.toSQLException(e);
                } finally {
                    activeTx = null;
                    explicitBegin = false;
                }
            }
            this.autoCommit = autoCommit;
        }
    }

    @Override
    public synchronized boolean getAutoCommit() throws SQLException {
        ensureOpen();
        return autoCommit;
    }

    @Override
    public synchronized void commit() throws SQLException {
        ensureOpen();
        // autocommit: no-op instead of SQLException, matching H2 and earlier SeonSQL releases
        if (activeTx != null && activeTx.isActive()) {
            try {
                database.commit(activeTx);
            } catch (RuntimeException e) {
                throw SeonSqlException.toSQLException(e);
            } finally {
                activeTx = null;
                explicitBegin = false;
            }
        }
    }

    @Override
    public synchronized void rollback() throws SQLException {
        ensureOpen();
        // autocommit: no-op instead of SQLException, matching H2 and earlier SeonSQL releases
        if (activeTx != null && activeTx.isActive()) {
            try {
                database.rollback(activeTx);
            } catch (RuntimeException e) {
                throw SeonSqlException.toSQLException(e);
            } finally {
                activeTx = null;
                explicitBegin = false;
            }
        }
    }

    /** Closes open statements and their result sets and rolls back; the database stays open until JVM shutdown. */
    @Override
    public void close() throws SQLException {
        closed = true;
        releaseResources();
    }

    /** @throws SQLException first failure while closing the statements or rolling back */
    private synchronized void releaseResources() throws SQLException {
        if (released) {
            return;
        }
        released = true;
        SQLException failure = null;
        try {
            for (SeonStatement statement : List.copyOf(openStatements)) {
                statement.close();
            }
            if (activeTx != null && activeTx.isActive() && !database.isClosed()) {
                database.rollback(activeTx);
            }
        } catch (RuntimeException e) {
            failure = SeonSqlException.toSQLException(e);
        } finally {
            openStatements.clear();
            activeTx = null;
            explicitBegin = false;
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        ensureOpen();
        return new SeonDatabaseMetaData(this);
    }

    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {
        ensureOpen();
        this.readOnly = readOnly;
    }

    @Override
    public boolean isReadOnly() throws SQLException {
        ensureOpen();
        return readOnly;
    }

    @Override
    public void setCatalog(String catalog) {
    }

    @Override
    public String getCatalog() {
        return "PUBLIC";
    }

    /**
     * The engine runs READ_COMMITTED (read locks end with the statement); READ_UNCOMMITTED is raised to it.
     * @throws SQLException 0A000 for REPEATABLE_READ, SERIALIZABLE and NONE, HY024 for an unknown level
     */
    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        ensureOpen();
        switch (level) {
            case Connection.TRANSACTION_READ_UNCOMMITTED, Connection.TRANSACTION_READ_COMMITTED -> {
            }
            case Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE ->
                    throw SeonSqlException.toSQLException(
                            "Only READ_COMMITTED isolation is available", SqlState.UNSUPPORTED_FEATURE);
            case Connection.TRANSACTION_NONE -> throw SeonSqlException.toSQLException(
                    "Transactions cannot be disabled", SqlState.UNSUPPORTED_FEATURE);
            default -> throw SeonSqlException.toSQLException(
                    "Unknown transaction isolation level " + level, SqlState.INVALID_ARGUMENT);
        }
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        ensureOpen();
        return Connection.TRANSACTION_READ_COMMITTED;
    }

    @Override
    public SQLWarning getWarnings() {
        return null;
    }

    @Override
    public void clearWarnings() {
    }

    @Override
    public Map<String, Class<?>> getTypeMap() {
        return Collections.emptyMap();
    }

    @Override
    public void setTypeMap(Map<String, Class<?>> map) {
    }

    @Override
    public void setHoldability(int holdability) {
        this.holdability = holdability;
    }

    @Override
    public int getHoldability() {
        return holdability;
    }

    @Override
    public Savepoint setSavepoint() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public Savepoint setSavepoint(String name) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void rollback(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void releaseSavepoint(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public Clob createClob() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public Blob createBlob() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public NClob createNClob() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public SQLXML createSQLXML() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    /** A poisoned database reports false so a pool evicts the connection and the next one reopens it. */
    @Override
    public boolean isValid(int timeout) throws SQLException {
        if (timeout < 0) {
            throw SeonSqlException.toSQLException("timeout must not be negative: " + timeout, SqlState.INVALID_ARGUMENT);
        }
        return !closed && !database.isClosed() && !database.isPoisoned();
    }

    @Override
    public void setClientInfo(String name, String value) throws SQLClientInfoException {
    }

    @Override
    public void setClientInfo(Properties properties) throws SQLClientInfoException {
    }

    @Override
    public String getClientInfo(String name) {
        return null;
    }

    @Override
    public Properties getClientInfo() {
        return new Properties();
    }

    @Override
    public Array createArrayOf(String typeName, Object[] elements) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public Struct createStruct(String typeName, Object[] attributes) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setSchema(String schema) {
    }

    @Override
    public String getSchema() {
        return "PUBLIC";
    }

    /** Marks the connection closed without taking its lock; the cleanup waits for running work on the executor. */
    @Override
    public void abort(Executor executor) throws SQLException {
        if (executor == null) {
            throw SeonSqlException.toSQLException("abort requires an executor", SqlState.NULL_ARGUMENT);
        }
        if (closed) {
            return;
        }
        closed = true;
        try {
            executor.execute(() -> {
                try {
                    releaseResources();
                } catch (SQLException ignored) {
                }
            });
        } catch (RuntimeException e) {
            // released stays false, so a later close() still rolls back and closes the statements
            throw SeonSqlException.toSQLException("abort executor rejected the cleanup",
                    SqlState.INTERNAL_ERROR.getCode(), e);
        }
    }

    @Override
    public void setNetworkTimeout(Executor executor, int milliseconds) {
    }

    @Override
    public int getNetworkTimeout() {
        return 0;
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Cannot unwrap to " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}

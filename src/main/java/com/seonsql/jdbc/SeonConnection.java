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
import java.util.concurrent.Executor;

public final class SeonConnection implements Connection {
    private final SeonDatabase database;
    private final QueryExecutor queryExecutor;
    private final String url;
    private final boolean h2CompatMode;
    private boolean autoCommit = true;
    private boolean readOnly = false;
    private boolean closed = false;
    private int transactionIsolation = Connection.TRANSACTION_READ_COMMITTED;
    private int holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT;
    private Transaction activeTx;
    private boolean explicitBegin = false;

    public SeonConnection(SeonDatabase database, String url, boolean h2CompatMode) {
        this.database = database;
        this.queryExecutor = new QueryExecutor(database);
        this.url = url;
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

    synchronized QueryResult executeSql(String sql, List<Value> params) throws SQLException {
        ensureOpen();
        try {
            Statement parsed = SqlParser.parse(sql);
            if (parsed instanceof Statement.TransactionStmt txStmt) {
                switch (txStmt.action()) {
                    case BEGIN -> {
                        if (activeTx == null || !activeTx.isActive()) {
                            activeTx = database.beginTransaction();
                        }
                        explicitBegin = true;
                    }
                    case COMMIT -> {
                        if (activeTx != null && activeTx.isActive()) {
                            database.commit(activeTx);
                            activeTx = null;
                        }
                        explicitBegin = false;
                    }
                    case ROLLBACK -> {
                        if (activeTx != null && activeTx.isActive()) {
                            database.rollback(activeTx);
                            activeTx = null;
                        }
                        explicitBegin = false;
                    }
                }
                return QueryResult.ofUpdate(0);
            }

            if (autoCommit && !explicitBegin) {
                Transaction tx = database.beginTransaction();
                try {
                    QueryResult res = queryExecutor.execute(parsed, tx, params == null ? Collections.emptyList() : params);
                    database.commit(tx);
                    return res;
                } catch (RuntimeException e) {
                    database.rollback(tx);
                    throw e;
                }
            } else {
                if (activeTx == null || !activeTx.isActive()) {
                    activeTx = database.beginTransaction();
                }
                return queryExecutor.execute(parsed, activeTx, params == null ? Collections.emptyList() : params);
            }
        } catch (SeonSqlException e) {
            throw e.toSQLException();
        } catch (RuntimeException e) {
            throw new SQLException(e.getMessage(), SqlState.INTERNAL_ERROR.getCode(), e);
        }
    }

    private void ensureOpen() throws SQLException {
        if (closed) {
            throw new SQLException("Connection is closed", SqlState.CONNECTION_CLOSED.getCode());
        }
    }

    @Override
    public java.sql.Statement createStatement() throws SQLException {
        ensureOpen();
        return new SeonStatement(this);
    }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        ensureOpen();
        return new SeonStatement(this);
    }

    @Override
    public java.sql.Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        ensureOpen();
        return new SeonStatement(this);
    }

    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        ensureOpen();
        return new SeonPreparedStatement(this, sql);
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
                database.commit(activeTx);
                activeTx = null;
                explicitBegin = false;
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
        if (activeTx != null && activeTx.isActive()) {
            try {
                database.commit(activeTx);
            } catch (SeonSqlException e) {
                throw e.toSQLException();
            } finally {
                activeTx = null;
                explicitBegin = false;
            }
        }
    }

    @Override
    public synchronized void rollback() throws SQLException {
        ensureOpen();
        if (activeTx != null && activeTx.isActive()) {
            try {
                database.rollback(activeTx);
            } catch (SeonSqlException e) {
                throw e.toSQLException();
            } finally {
                activeTx = null;
                explicitBegin = false;
            }
        }
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            if (activeTx != null && activeTx.isActive() && !database.isClosed()) {
                database.rollback(activeTx);
            }
            activeTx = null;
            closed = true;
        }
    }

    @Override
    public synchronized boolean isClosed() {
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

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        ensureOpen();
        this.transactionIsolation = level;
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        ensureOpen();
        return transactionIsolation;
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

    @Override
    public boolean isValid(int timeout) {
        return !closed && !database.isClosed();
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

    @Override
    public void abort(Executor executor) {
        close();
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

package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Session on a database of this JVM. */
public final class EmbeddedSession implements SqlSession {
    private final SeonDatabase database;
    private final QueryExecutor queryExecutor;
    private boolean autoCommit = true;
    private int transactionIsolation = Connection.TRANSACTION_READ_COMMITTED;
    private Transaction activeTx;
    private boolean explicitBegin = false;

    public EmbeddedSession(SeonDatabase database) {
        this.database = database;
        this.queryExecutor = new QueryExecutor(database);
    }

    public SeonDatabase getDatabase() {
        return database;
    }

    /** @return true while a transaction is open that the next statement would join */
    public boolean hasOpenTransaction() {
        return activeTx != null && activeTx.isActive();
    }

    /** @return true while the open transaction holds any writer permit (DML or exclusive DDL) */
    public boolean holdsWriter() {
        return activeTx != null && activeTx.isActive() && activeTx.isWriter();
    }

    /** @return true while the open transaction holds the exclusive DDL barrier */
    public boolean holdsExclusiveWriter() {
        return activeTx != null && activeTx.isActive() && activeTx.isExclusiveWriter();
    }

    @Override
    public QueryResult execute(String sql, List<Value> params, Expect expect, int maxRows, StatementLimit limit)
            throws SQLException {
        try {
            Statement parsed = database.parsedStatements.parse(sql);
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
                limit.check();
                switch (txStmt.action()) {
                    case BEGIN -> {
                        if (activeTx == null || !activeTx.isActive()) {
                            activeTx = database.beginTransaction(transactionIsolation);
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
                    case SAVEPOINT -> {
                        if (autoCommit && !explicitBegin) {
                            throw new SeonSqlException(SqlState.INVALID_TRANSACTION_STATE,
                                    "A savepoint needs a transaction; turn autocommit off or run BEGIN first");
                        }
                        if (activeTx == null || !activeTx.isActive()) {
                            activeTx = database.beginTransaction(transactionIsolation);
                        }
                        activeTx.addUserSavepoint(txStmt.savepoint(), savepointId(params));
                    }
                    case ROLLBACK_TO, RELEASE -> {
                        int position = hasOpenTransaction()
                                ? activeTx.findUserSavepoint(txStmt.savepoint(), savepointId(params)) : -1;
                        if (position < 0) {
                            throw new SeonSqlException(SqlState.INVALID_SAVEPOINT,
                                    "Savepoint does not exist: " + txStmt.savepoint());
                        }
                        if (txStmt.action() == Statement.TransactionStmt.TxAction.RELEASE) {
                            activeTx.dropUserSavepoints(position);
                        } else {
                            database.rollbackToSavepoint(activeTx, activeTx.getUserSavepoint(position));
                            activeTx.dropUserSavepoints(position + 1);
                        }
                    }
                }
                return QueryResult.ofUpdate(0);
            }

            if (autoCommit && !explicitBegin) {
                Transaction tx = database.beginTransaction(transactionIsolation);
                try {
                    QueryResult res = runStatement(parsed, tx, params, limit);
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
                    activeTx = database.beginTransaction(transactionIsolation);
                }
                return runStatement(parsed, activeTx, params, limit);
            }
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    @Override
    public int countParameters(String sql) {
        return database.parsedStatements.countParameters(sql);
    }

    /** @return the number SeonConnection sends along with a savepoint statement, 0 when the statement is plain SQL */
    private static int savepointId(List<Value> params) {
        return params == null || params.isEmpty() ? 0 : params.get(0).asInt();
    }

    /** Deep expression trees (long flat operator chains) overflow in evaluation; commit-time Errors still propagate. */
    private QueryResult runStatement(Statement parsed, Transaction tx, List<Value> params, StatementLimit limit) {
        tx.setLimit(limit);
        try {
            return queryExecutor.execute(parsed, tx, params == null ? Collections.emptyList() : params);
        } catch (StackOverflowError e) {
            throw new SeonSqlException(SqlState.STATEMENT_TOO_COMPLEX, "Statement too deeply nested", e);
        } finally {
            tx.setLimit(StatementLimit.NONE);
        }
    }

    @Override
    public void setAutoCommit(boolean autoCommit) throws SQLException {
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
    public boolean isAutoCommit() {
        return autoCommit;
    }

    @Override
    public void commit() throws SQLException {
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
    public void rollback() throws SQLException {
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

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        this.transactionIsolation = level;
    }

    @Override
    public int getTransactionIsolation() {
        return transactionIsolation;
    }

    @Override
    public QueryResult metadata(CatalogQueries.Kind kind, List<String> args) throws SQLException {
        try {
            database.checkOpen();
            // only an exclusive DDL writer can change the live catalog before commit
            Map<String, TableMetadata> tables = holdsExclusiveWriter()
                    ? database.getCatalog().copyTables()
                    : database.committedTables();
            return CatalogQueries.run(database, tables, kind, args);
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    /** A poisoned database reports false so a pool evicts the connection and the next one reopens it. */
    @Override
    public boolean isValid(int timeoutSeconds) {
        return !database.isClosed() && !database.isPoisoned();
    }

    @Override
    public boolean isInMemory() {
        return database.isInMemory();
    }

    @Override
    public void setNetworkTimeout(int milliseconds) {
    }

    @Override
    public int getNetworkTimeout() {
        return 0;
    }

    @Override
    public void abort() {
    }

    @Override
    public void close() throws SQLException {
        try {
            if (activeTx != null && activeTx.isActive() && !database.isClosed()) {
                database.rollback(activeTx);
            }
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        } finally {
            activeTx = null;
            explicitBegin = false;
        }
    }
}

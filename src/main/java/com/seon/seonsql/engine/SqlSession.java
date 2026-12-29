package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.type.Value;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Statement execution and transaction state behind one JDBC connection.
 * @implNote not thread safe except countParameters, isValid, setNetworkTimeout and abort; the caller serializes the rest
 */
public interface SqlSession {
    /**
     * Result shape a JDBC execute method accepts; checked before the statement runs.
     * @implNote the ordinal is part of the wire protocol, so only append
     */
    enum Expect {
        ANY, QUERY, UPDATE
    }

    /**
     * @param maxRows rows the caller will keep, 0 or less for all; only a hint, more rows may come back
     * @param limit stops and undoes the statement; a remote session passes on its time limit and does not see cancel()
     */
    QueryResult execute(String sql, List<Value> params, Expect expect, int maxRows, StatementLimit limit) throws SQLException;

    /** @throws SeonSqlException 42000 when sql cannot be split into tokens */
    default int countParameters(String sql) {
        return SqlParser.countParameters(sql);
    }

    /** Commits an open transaction when autocommit is switched on; a failed commit leaves the mode unchanged. */
    void setAutoCommit(boolean autoCommit) throws SQLException;

    boolean isAutoCommit();

    /** No-op without an open transaction. */
    void commit() throws SQLException;

    /** No-op without an open transaction. */
    void rollback() throws SQLException;

    /** Sets the isolation level for subsequent transactions (READ_COMMITTED or REPEATABLE_READ). */
    default void setTransactionIsolation(int level) throws SQLException {
    }

    default int getTransactionIsolation() {
        return Connection.TRANSACTION_READ_COMMITTED;
    }

    /** @param args see {@link CatalogQueries.Kind}; null elements are allowed */
    QueryResult metadata(CatalogQueries.Kind kind, List<String> args) throws SQLException;

    boolean isValid(int timeoutSeconds);

    boolean isInMemory();

    void setNetworkTimeout(int milliseconds);

    /** @return 0 for no limit */
    int getNetworkTimeout();

    /** Breaks off a blocked call from another thread; {@link #close()} must still follow. */
    void abort();

    /** Announces {@link #close()}: breaks off a call that another thread waits for on the network. */
    default void beginClose() {
    }

    /** Rolls back an open transaction; the database stays open. */
    void close() throws SQLException;
}

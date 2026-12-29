package com.seon.seonsql.exception;

import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLNonTransientException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientException;

public class SeonSqlException extends RuntimeException {
    private final SqlState sqlState;

    public SeonSqlException(SqlState sqlState) {
        super(sqlState.getDefaultMessage());
        this.sqlState = sqlState;
    }

    public SeonSqlException(SqlState sqlState, String detail) {
        super(detail);
        this.sqlState = sqlState;
    }

    public SeonSqlException(SqlState sqlState, String detail, Throwable cause) {
        super(detail, cause);
        this.sqlState = sqlState;
    }

    public SqlState getSqlState() {
        return sqlState;
    }

    public SQLException toSQLException() {
        return toSQLException(getMessage(), sqlState.getCode(), this);
    }

    /** Any RuntimeException at a JDBC boundary; non-SeonSQL exceptions become HY000. */
    public static SQLException toSQLException(RuntimeException e) {
        if (e instanceof SeonSqlException seon) {
            return seon.toSQLException();
        }
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        return new SQLException(message, SqlState.INTERNAL_ERROR.getCode(), e);
    }

    public static SQLException toSQLException(String message, SqlState state) {
        return toSQLException(message, state.getCode(), null);
    }

    /** The java.sql subclass follows the SQLSTATE class so pools and ORMs can classify by type. */
    public static SQLException toSQLException(String message, String state, Throwable cause) {
        if (state == null) {
            return new SQLException(message, null, cause);
        }
        if (state.startsWith("23")) {
            return new SQLIntegrityConstraintViolationException(message, state, errorCode(state), cause);
        }
        if (state.startsWith("40")) {
            return new SQLTransactionRollbackException(message, state, errorCode(state), cause);
        }
        // a lock timeout undoes only the statement; the transaction stays open and the retry may succeed
        if (state.equals(SqlState.LOCK_TIMEOUT.getCode())) {
            return new SQLTransientException(message, state, errorCode(state), cause);
        }
        if (state.equals(SqlState.QUERY_CANCELED.getCode())) {
            return new SQLTimeoutException(message, state, errorCode(state), cause);
        }
        if (state.startsWith("08") || state.equals(SqlState.DATABASE_IN_USE.getCode())) {
            return new SQLNonTransientConnectionException(message, state, cause);
        }
        if (state.equals(SqlState.UNSUPPORTED_FEATURE.getCode())) {
            return new SQLFeatureNotSupportedException(message, state, cause);
        }
        if (state.startsWith("22")) {
            return new SQLDataException(message, state, cause);
        }
        if (state.startsWith("42")) {
            return new SQLSyntaxErrorException(message, state, cause);
        }
        if (state.startsWith("28")) {
            return new SQLInvalidAuthorizationSpecException(message, state, cause);
        }
        if (state.equals(SqlState.DATABASE_POISONED.getCode())) {
            return new SQLNonTransientException(message, state, cause);
        }
        return new SQLException(message, state, cause);
    }

    /**
     * The numbers of H2, by which the H2Dialect of Hibernate and the H2 error table of Spring classify.
     * @implNote made from the SQLSTATE alone, as nothing else of a failure arrives from a remote server
     */
    private static int errorCode(String state) {
        return switch (state) {
            case "23502" -> 23502;
            case "23503" -> 23503;
            case "23505" -> 23505;
            case "23514" -> 23513;
            case "40001", "40P01" -> 40001;
            case "55P03" -> 50200;
            case "57014" -> 57014;
            default -> 0;
        };
    }
}

package com.seonsql.exception;

import java.sql.SQLException;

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
        return new SQLException(getMessage(), sqlState.getCode(), this);
    }
}

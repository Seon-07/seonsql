package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.sql.SQLException;
import java.sql.Savepoint;

/**
 * Savepoint set through a connection.
 * @param id unique within the connection
 * @param name null when it was set without one
 */
record SeonSavepoint(SeonConnection connection, int id, String name) implements Savepoint {
    @Override
    public int getSavepointId() throws SQLException {
        if (name != null) {
            throw SeonSqlException.toSQLException("A named savepoint has no id", SqlState.INVALID_SAVEPOINT);
        }
        return id;
    }

    @Override
    public String getSavepointName() throws SQLException {
        if (name == null) {
            throw SeonSqlException.toSQLException("The savepoint was set without a name", SqlState.INVALID_SAVEPOINT);
        }
        return name;
    }
}

package com.seon.seonsql.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlStateMappingTest {
    @ParameterizedTest
    @CsvSource({
            "DATABASE_IN_USE, 55006, java.sql.SQLNonTransientConnectionException",
            "CONNECTION_FAILURE, 08006, java.sql.SQLNonTransientConnectionException",
            "CONNECTION_REJECTED, 08004, java.sql.SQLNonTransientConnectionException",
            "PROTOCOL_VIOLATION, 08P01, java.sql.SQLNonTransientConnectionException",
            "INVALID_PASSWORD, 28P01, java.sql.SQLInvalidAuthorizationSpecException",
            "PROGRAM_LIMIT_EXCEEDED, 54000, java.sql.SQLException",
            "OUT_OF_MEMORY, 53200, java.sql.SQLException",
            "QUERY_CANCELED, 57014, java.sql.SQLTimeoutException"
    })
    @DisplayName("States of the file lock, the remote protocol and statement limits map to the java.sql subclass of their class")
    void mapsToSubclass(SqlState state, String code, Class<? extends SQLException> type) {
        // when
        SQLException e = SeonSqlException.toSQLException("m", state);

        // then
        assertEquals(code, e.getSQLState());
        assertEquals(type, e.getClass());
    }
}

package com.seon.seonsql.jdbc;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The H2 dialect of Hibernate finds the name of a violated constraint in the text of the message. */
class ConstraintNameTest {
    private String url;
    private Connection con;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        con = TestDb.connect(url);
        st = con.createStatement();
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
        st.execute("""
                CREATE TABLE t (id INT PRIMARY KEY, code INT UNIQUE, x INT, y INT, z INT NOT NULL,
                  CONSTRAINT uq_xy UNIQUE (x, y), CONSTRAINT ck_z CHECK (z > 0), CHECK (code < 1000),
                  CONSTRAINT fk_t_p FOREIGN KEY (x, y) REFERENCES p)""");
        st.execute("CREATE TABLE u (x INT, y INT, FOREIGN KEY (y, x) REFERENCES p (b, a))");
        st.execute("CREATE UNIQUE INDEX ux_z ON t (z)");
        st.execute("INSERT INTO p VALUES (1, 1), (1, 2), (2, 2)");
        st.execute("INSERT INTO t VALUES (1, 10, 1, 1, 5)");
        st.execute("INSERT INTO u VALUES (2, 2), (2, 2)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        con.close();
        TestDb.closeDatabase(url);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "INSERT INTO t VALUES (1, 11, 1, 2, 6)             | 23505 | PK_t      | [1]",
            "INSERT INTO t VALUES (2, 10, 1, 2, 6)             | 23505 | __uq_code | [10]",
            "INSERT INTO t VALUES (2, 11, 1, 1, 6)             | 23505 | uq_xy     | [1, 1]",
            "INSERT INTO t VALUES (2, 11, 1, 2, 5)             | 23505 | ux_z      | [5]",
            "CREATE UNIQUE INDEX ux_u ON u (x)                 | 23505 | ux_u      | [2]",
            "ALTER TABLE u ADD CONSTRAINT uq_u UNIQUE (y, x)   | 23505 | uq_u      | [2, 2]",
            "ALTER TABLE u ADD PRIMARY KEY (x, y)              | 23505 | PK_u      | [2, 2]",
            "INSERT INTO t VALUES (2, 11, 7, 8, 6)             | 23503 | fk_t_p    | (7, 8)",
            "UPDATE t SET y = 9                                | 23503 | fk_t_p    | (1, 9)",
            "INSERT INTO u VALUES (3, 4)                       | 23503 | FK_u_y_x  | (4, 3)",
            "DELETE FROM p WHERE b = 1                         | 23503 | fk_t_p    | [1, 1]",
            "UPDATE p SET a = 5 WHERE a = 2                    | 23503 | FK_u_y_x  | [2, 2]",
            "INSERT INTO t VALUES (2, 11, 1, 2, 0)             | 23513 | ck_z      | t",
            "INSERT INTO t VALUES (2, 1000, 1, 2, 6)           | 23513 | __ck_1    | t",
            "INSERT INTO t VALUES (2, 11, 1, 2, NULL)          | 23502 | z         | z",
            "UPDATE t SET z = NULL                             | 23502 | z         | z"
    })
    @DisplayName("the message of a violation has the constraint name where the dialect looks for it, and the values")
    void nameInMessage(String sql, int errorCode, String name, String values) {
        // when
        SQLException e = assertThrows(SQLException.class, () -> st.execute(sql));

        // then
        assertEquals(errorCode, e.getErrorCode(), e.getMessage());
        assertEquals(name, extract(errorCode, e.getMessage()), e.getMessage());
        assertTrue(e.getMessage().contains(values), e.getMessage());
    }

    @Test
    @DisplayName("SET NULL on a NOT NULL column names the column")
    void setNull() throws SQLException {
        st.execute("CREATE TABLE n (x INT NOT NULL, y INT, FOREIGN KEY (x, y) REFERENCES p ON DELETE SET NULL)");
        st.execute("INSERT INTO n VALUES (1, 2)");

        SQLException e = assertThrows(SQLException.class, () -> st.execute("DELETE FROM p WHERE b = 2"));

        assertEquals("x", extract(e.getErrorCode(), e.getMessage()), e.getMessage());
    }

    /** Same rules as the ViolatedConstraintNameExtractor of H2Dialect 7.4.5. */
    private static String extract(int errorCode, String message) {
        String name = switch (errorCode) {
            case 23505 -> between(message, "violation: \"", "\"");
            case 23503, 23506, 23513, 23514 -> between(message, "constraint violation: \"", ":");
            case 23502 -> between(message, "column \"", "\"");
            default -> null;
        };
        return errorCode == 23505 && name != null && name.indexOf(" ON") > 0 ? name.substring(0, name.indexOf(" ON")) : name;
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start);
        int to = from < 0 ? -1 : text.indexOf(end, from + start.length());
        return to < 0 ? null : text.substring(from + start.length(), to);
    }
}

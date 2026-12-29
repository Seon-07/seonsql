package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** One database with a table emp of departments, for statements that change many rows. */
abstract class BulkDmlTestSupport {
    protected String url;
    protected Connection conn;
    protected Statement st;
    protected SeonDatabase db;

    @BeforeEach
    void openDatabase() throws SQLException {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        conn = TestDb.connect(url);
        st = conn.createStatement();
        db = conn.unwrap(SeonConnection.class).getDatabase();
        st.execute("create table dept (id int primary key, name varchar(20))");
        st.execute("create table emp (id int primary key, name varchar(20), dept_id int, age int default 20)");
        st.execute("insert into dept values (1, 'dev'), (2, 'ops')");
        st.execute("insert into emp values (1, 'a', 1, 31), (2, 'b', 1, 32), (3, 'c', 2, 33), (4, 'd', null, 34)");
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    protected String rows(String sql) throws SQLException {
        return rows(conn, sql);
    }

    protected static String rows(Connection from, String sql) throws SQLException {
        try (Statement statement = from.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            StringJoiner rows = new StringJoiner(" ");
            while (rs.next()) {
                StringJoiner row = new StringJoiner(",");
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row.toString());
            }
            return rows.toString();
        }
    }

    protected void assertFails(String sqlState, String sql) {
        assertEquals(sqlState, assertThrows(SQLException.class, () -> st.executeUpdate(sql), sql).getSQLState(), sql);
    }
}

package com.seon.seonsql.console;

import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleColumnTypeTest {
    @Test
    @DisplayName("The DDL shows the declared names of character columns and makes the same table again")
    void declaredNames() throws SQLException {
        String ddl = "";
        String columns = "    a VARCHAR(20),\n    b TEXT,\n    c CHAR(3),\n    d CLOB,\n    e TEXT,\n    f UUID,\n    g TEXT\n";
        for (String create : new String[] {
                "CREATE TABLE t (a VARCHAR(20), b VARCHAR, c CHARACTER(3), d CLOB, e ENUM('x','y'), f uuid, g TEXT)", null}) {
            try (Connection conn = TestDb.connect(TestDb.uniqueMemUrl()); Statement st = conn.createStatement()) {
                st.execute(create == null ? ddl : create);
                SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
                ddl = (String) ConsoleApi.buildDdl(db, "t").get("ddl");
                assertTrue(ddl.contains(columns), ddl);
            }
        }
    }
}

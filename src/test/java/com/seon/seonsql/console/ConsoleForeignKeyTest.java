package com.seon.seonsql.console;

import com.seon.seonsql.engine.QueryExecutor;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleForeignKeyTest {
    private static void execute(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        new QueryExecutor(db).executeSql(sql, tx, List.of());
        db.commit(tx);
    }

    @Test
    @DisplayName("a quote in the default of a BINARY column stays inside of the DDL text")
    void quoteInDefault() {
        try (SeonDatabase db = new SeonDatabase("console_quote", null, 64); SeonDatabase other = new SeonDatabase("console_quote2", null, 64)) {
            execute(db, "CREATE TABLE b (id INT PRIMARY KEY, d VARBINARY(20) DEFAULT 'it''s')");
            String ddl = (String) ConsoleApi.buildDdl(db, "b").get("ddl");
            assertTrue(ddl.contains("DEFAULT 'it''s'"), ddl);
            execute(other, ddl.substring(0, ddl.lastIndexOf(';')));
            assertEquals(ddl, ConsoleApi.buildDdl(other, "b").get("ddl"));
        }
    }

    @Test
    @DisplayName("the console shows every column of a composite key, and its DDL creates the same table again")
    void compositeKey() {
        // given
        try (SeonDatabase db = new SeonDatabase("console_fk", null, 64); SeonDatabase other = new SeonDatabase("console_fk2", null, 64)) {
            execute(db, "CREATE TABLE child (x INT, y INT, z INT, FOREIGN KEY (x, y) REFERENCES parent, "
                    + "CONSTRAINT fk_zx FOREIGN KEY (z, x) REFERENCES parent (b, a) ON DELETE CASCADE)");
            String early = (String) ConsoleApi.buildDdl(db, "child").get("ddl");
            String parent = "CREATE TABLE parent (a INT, b INT, PRIMARY KEY (a, b))";
            execute(db, parent);

            // when
            String ddl = (String) ConsoleApi.buildDdl(db, "child").get("ddl");
            execute(other, parent);
            execute(other, ddl.substring(0, ddl.lastIndexOf(';')));

            // then
            assertTrue(early.contains("FOREIGN KEY (x, y) REFERENCES parent,"), early);
            assertTrue(ddl.contains("FOREIGN KEY (x, y) REFERENCES parent (a, b)"), ddl);
            assertEquals(ddl, ConsoleApi.buildDdl(other, "child").get("ddl"));
            List<?> tables = (List<?>) ConsoleApi.buildSchema(db).get("tables");
            Map<?, ?> key = (Map<?, ?>) ((List<?>) ((Map<?, ?>) tables.get(0)).get("foreignKeys")).get(0);
            assertEquals(List.of("x", "y"), key.get("columns"));
            assertEquals(List.of("a", "b"), key.get("referencedColumns"));
        }
    }
}

package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.DatabaseFileLock;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TodoBugFixesTest {
    @TempDir
    Path dir;

    @Test
    @DisplayName("Bug 1: A failing init script releases the DB file lock when the connect opened the database")
    void failedInitScriptReleasesFileLock() throws Exception {
        Path badScript = dir.resolve("bad_init.sql");
        Files.writeString(badScript, "CREATE TABLE ok (id INT); THIS IS INVALID SQL;");
        Path basePath = dir.resolve("init_fail_db");
        String url = "jdbc:seonsql:file:" + basePath + ";init=file:" + badScript;

        SQLException ex = assertThrows(SQLException.class, () -> TestDb.connect(url));
        assertEquals("42000", ex.getSQLState());

        // The database must have been abandoned so the file lock is free immediately
        try (DatabaseFileLock lock = DatabaseFileLock.acquire(basePath)) {
            assertNotNull(lock);
        }

        // Fixing the script and connecting again must succeed
        Files.writeString(badScript, "CREATE TABLE ok (id INT PRIMARY KEY);");
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO ok VALUES (1)");
        } finally {
            TestDb.closeDatabase("jdbc:seonsql:file:" + basePath);
        }
    }

    @Test
    @DisplayName("Bug 2: UPDATE and DELETE with self-referencing subqueries evaluate all candidates against the pre-statement snapshot")
    void selfReferencingSubqueryInDeleteAndUpdate() {
        SeonDatabase db = new SeonDatabase("bug2", null, 64);
        try {
            autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
            autocommit(db, "INSERT INTO t VALUES (1, 10), (2, 20), (3, 30), (4, 40)");

            // DELETE: rows 2, 3, 4 all have a predecessor (id - 1) before the statement starts; all 3 must be deleted
            int deleted = autocommit(db, "DELETE FROM t WHERE EXISTS (SELECT 1 FROM t p WHERE p.id = t.id - 1)").getUpdateCount();
            assertEquals(3, deleted);
            assertEquals(List.of("1:10"), rows(db, "SELECT id, v FROM t ORDER BY id"));

            // UPDATE: swap/shift values from predecessor row using self-referencing scalar subquery
            autocommit(db, "INSERT INTO t VALUES (2, 20), (3, 30)");
            int updated = autocommit(db,
                    "UPDATE t SET v = (SELECT p.v FROM t p WHERE p.id = t.id - 1) "
                            + "WHERE EXISTS (SELECT 1 FROM t p WHERE p.id = t.id - 1)").getUpdateCount();
            assertEquals(2, updated);
            // Row 2 gets old row 1's value (10); row 3 gets old row 2's value (20, NOT already-updated 10!)
            assertEquals(List.of("1:10", "2:10", "3:20"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        } finally {
            db.close();
        }
    }

    @Test
    @DisplayName("Bug 3: Standalone NEXT VALUE FOR survives crash even when no writer commits afterwards")
    void standaloneSequenceAdvanceSurvivesCrash() {
        Path basePath = dir.resolve("seq_crash");
        SeonDatabase db = new SeonDatabase("seq-crash-1", basePath, 16);
        try {
            autocommit(db, "CREATE SEQUENCE s START WITH 10 INCREMENT BY 5");
            db.checkpoint();

            assertEquals(List.of("10"), rows(db, "SELECT NEXT VALUE FOR s"));
            assertEquals(List.of("15"), rows(db, "SELECT NEXT VALUE FOR s"));
            // Crash immediately without any writer commit
            db.simulateCrashForTest();
        } finally {
            db.close();
        }

        SeonDatabase reopened = new SeonDatabase("seq-crash-2", basePath, 16);
        try {
            assertEquals(List.of("20"), rows(reopened, "SELECT NEXT VALUE FOR s"));
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("Bug 4: A foreign key declared before its parent table is checked against the keys of the parent once that is created")
    void foreignKeyBeforeParentExists() {
        SeonDatabase db = new SeonDatabase("bug4", null, 64);
        try {
            autocommit(db, "CREATE TABLE child (a INT, b INT, FOREIGN KEY (a, b) REFERENCES parent (a, b))");
            autocommit(db, "CREATE TABLE child2 (a INT, b INT, FOREIGN KEY (a, b) REFERENCES parent)");
            for (String key : List.of("PRIMARY KEY (a)", "PRIMARY KEY (a, c)", "PRIMARY KEY (a, b, c)", "UNIQUE (a, b)")) {
                SeonSqlException wrongKey = assertThrows(SeonSqlException.class,
                        () -> autocommit(db, "CREATE TABLE parent (a INT, b INT, c INT, " + key + ")"));
                assertEquals(SqlState.INVALID_FOREIGN_KEY, wrongKey.getSqlState(), key);
            }
            autocommit(db, "CREATE TABLE parent (a INT, b INT, c INT, PRIMARY KEY (b, a))");
            autocommit(db, "INSERT INTO parent VALUES (1, 2, 3)");
            autocommit(db, "INSERT INTO child VALUES (1, 2)");
            autocommit(db, "INSERT INTO child2 VALUES (2, 1)");
            for (String insert : List.of("INSERT INTO child VALUES (2, 1)", "INSERT INTO child2 VALUES (1, 2)")) {
                SeonSqlException orphan = assertThrows(SeonSqlException.class, () -> autocommit(db, insert));
                assertEquals(SqlState.FOREIGN_KEY_VIOLATION, orphan.getSqlState(), insert);
            }

            SeonSqlException mismatch = assertThrows(SeonSqlException.class,
                    () -> autocommit(db, "CREATE TABLE child3 (a INT, FOREIGN KEY (a) REFERENCES nowhere (a, b))"));
            assertEquals(SqlState.INVALID_FOREIGN_KEY, mismatch.getSqlState());

            // Forward-referenced single-column FK must also be validated when parent is created later
            autocommit(db, "CREATE TABLE child_ok (id INT PRIMARY KEY, pid INT REFERENCES future_parent (code))");
            SeonSqlException nonUniqueParent = assertThrows(SeonSqlException.class,
                    () -> autocommit(db, "CREATE TABLE future_parent (id INT PRIMARY KEY, code INT)"));
            assertEquals(SqlState.INVALID_FOREIGN_KEY, nonUniqueParent.getSqlState());

            // Creating future_parent with UNIQUE on code succeeds
            autocommit(db, "CREATE TABLE future_parent (id INT PRIMARY KEY, code INT UNIQUE)");
        } finally {
            db.close();
        }
    }
}

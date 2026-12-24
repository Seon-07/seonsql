package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.LockManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ReferentialActionTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("M-9: ON DELETE CASCADE runs through several levels and keeps the indexes in step")
    void deleteCascadeMultiLevel() throws SQLException {
        st.execute("CREATE TABLE g (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, g_id INT REFERENCES g (id) ON DELETE CASCADE)");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, p_id INT REFERENCES p (id) ON DELETE CASCADE)");
        st.executeUpdate("INSERT INTO g (id) VALUES (1), (2)");
        st.executeUpdate("INSERT INTO p (id, g_id) VALUES (10, 1), (11, 1), (12, 2)");
        st.executeUpdate("INSERT INTO c (id, p_id) VALUES (100, 10), (101, 11), (102, 12), (103, NULL)");

        assertEquals(1, st.executeUpdate("DELETE FROM g WHERE id = 1"));
        assertEquals(List.of("12"), column("SELECT id FROM p ORDER BY id"));
        assertEquals(List.of("102", "103"), column("SELECT id FROM c ORDER BY id"));
        assertEquals(List.of(), column("SELECT id FROM c WHERE id = 100"));
        st.executeUpdate("INSERT INTO p (id, g_id) VALUES (10, 2)");
        assertEquals(List.of("10", "12"), column("SELECT id FROM p ORDER BY id"));
    }

    @Test
    @DisplayName("M-9: a self-referencing tree cascades fully; cyclic and self-pointing rows terminate")
    void selfReferencingCascadeTerminates() throws SQLException {
        st.execute("CREATE TABLE node (id INT PRIMARY KEY, parent INT REFERENCES node (id) ON DELETE CASCADE)");
        st.executeUpdate("INSERT INTO node (id, parent) VALUES (1, NULL), (2, 1), (3, 2), (4, 3), (5, 1), (9, NULL)");
        st.executeUpdate("INSERT INTO node (id, parent) VALUES (20, 21), (21, 22), (22, 20), (30, 30)");

        assertEquals(1, st.executeUpdate("DELETE FROM node WHERE id = 1"));
        assertEquals(List.of("9", "20", "21", "22", "30"), column("SELECT id FROM node ORDER BY id"));
        assertEquals(1, st.executeUpdate("DELETE FROM node WHERE id = 21"));
        assertEquals(1, st.executeUpdate("DELETE FROM node WHERE id = 30"));
        assertEquals(List.of("9"), column("SELECT id FROM node ORDER BY id"));
    }

    @Test
    @DisplayName("M-9: ON UPDATE CASCADE follows a key chain and handles overlapping key shifts")
    void updateCascade() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE c (pid INT PRIMARY KEY REFERENCES p (id) ON UPDATE CASCADE)");
        st.execute("CREATE TABLE gc (id INT PRIMARY KEY, cid INT REFERENCES c (pid) ON UPDATE CASCADE)");
        st.executeUpdate("INSERT INTO p (id) VALUES (1), (2)");
        st.executeUpdate("INSERT INTO c (pid) VALUES (1), (2)");
        st.executeUpdate("INSERT INTO gc (id, cid) VALUES (100, 1), (101, 2)");
        assertEquals(1, st.executeUpdate("UPDATE p SET id = 10 WHERE id = 1"));
        assertEquals(List.of("2", "10"), column("SELECT pid FROM c ORDER BY pid"));
        assertEquals(List.of("100:10", "101:2"), rows("SELECT id, cid FROM gc ORDER BY id"));

        st.execute("CREATE TABLE t (id INT PRIMARY KEY, parent INT REFERENCES t (id) ON UPDATE CASCADE)");
        st.executeUpdate("INSERT INTO t (id, parent) VALUES (3, NULL), (2, 3), (1, 2)");
        assertEquals(3, st.executeUpdate("UPDATE t SET id = id + 1"));
        assertEquals(List.of("2:3", "3:4", "4:null"), rows("SELECT id, parent FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("M-9: SET NULL and SET DEFAULT rewrite children; NOT NULL is 23502, a missing default parent 23503")
    void setNullAndSetDefault() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE n (id INT PRIMARY KEY, pid INT REFERENCES p (id) ON DELETE SET NULL ON UPDATE SET NULL)");
        st.execute("CREATE TABLE d (id INT PRIMARY KEY, pid INT DEFAULT 0 REFERENCES p (id) ON DELETE SET DEFAULT)");
        st.execute("CREATE TABLE nn (id INT PRIMARY KEY, pid INT NOT NULL REFERENCES p (id) ON DELETE SET NULL)");
        st.executeUpdate("INSERT INTO p (id) VALUES (0), (1), (2), (3)");
        st.executeUpdate("INSERT INTO n (id, pid) VALUES (10, 1), (11, 2)");
        st.executeUpdate("INSERT INTO d (id, pid) VALUES (20, 1)");
        st.executeUpdate("INSERT INTO nn (id, pid) VALUES (30, 3)");

        assertEquals(1, st.executeUpdate("DELETE FROM p WHERE id = 1"));
        assertEquals(List.of("10:null", "11:2"), rows("SELECT id, pid FROM n ORDER BY id"));
        assertEquals(List.of("20:0"), rows("SELECT id, pid FROM d"));
        assertEquals(1, st.executeUpdate("UPDATE p SET id = 22 WHERE id = 2"));
        assertEquals(List.of("10:null", "11:null"), rows("SELECT id, pid FROM n ORDER BY id"));

        assertUpdateState("23502", "DELETE FROM p WHERE id = 3");
        assertEquals(List.of("30:3"), rows("SELECT id, pid FROM nn"));
        assertUpdateState("23503", "DELETE FROM p WHERE id = 0");
        assertEquals(List.of("0", "3", "22"), column("SELECT id FROM p ORDER BY id"));
        assertEquals(List.of("20:0"), rows("SELECT id, pid FROM d"));
    }

    @Test
    @DisplayName("M-9: a CHECK or RESTRICT failure deep in a cascade rolls back the whole statement")
    void failingCascadeRollsBackStatement() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pid INT REFERENCES p (id) ON DELETE CASCADE)");
        st.execute("CREATE TABLE gc (id INT PRIMARY KEY, cid INT REFERENCES c (id) ON DELETE RESTRICT)");
        st.execute("CREATE TABLE s (id INT PRIMARY KEY, pid INT REFERENCES p (id) ON DELETE SET NULL, CHECK (pid IS NOT NULL OR id < 50))");
        st.executeUpdate("INSERT INTO p (id) VALUES (1), (2)");
        st.executeUpdate("INSERT INTO c (id, pid) VALUES (10, 1), (11, 1), (12, 2)");
        st.executeUpdate("INSERT INTO gc (id, cid) VALUES (100, 11)");
        st.executeUpdate("INSERT INTO s (id, pid) VALUES (40, 2), (60, 2)");

        conn.setAutoCommit(false);
        assertUpdateState("23503", "DELETE FROM p WHERE id = 1");
        assertUpdateState("23514", "DELETE FROM p WHERE id = 2");
        assertEquals(List.of("1", "2"), column("SELECT id FROM p ORDER BY id"));
        assertEquals(List.of("10:1", "11:1", "12:2"), rows("SELECT id, pid FROM c ORDER BY id"));
        assertEquals(List.of("40:2", "60:2"), rows("SELECT id, pid FROM s ORDER BY id"));
        assertEquals(List.of("10"), column("SELECT id FROM c WHERE id = 10"));

        assertEquals(1, st.executeUpdate("DELETE FROM gc"));
        assertEquals(1, st.executeUpdate("DELETE FROM p WHERE id = 1"));
        assertEquals(List.of("12"), column("SELECT id FROM c ORDER BY id"));
        conn.rollback();
        conn.setAutoCommit(true);
        assertEquals(List.of("10", "11", "12"), column("SELECT id FROM c ORDER BY id"));
        assertEquals(List.of("11"), column("SELECT id FROM c WHERE id = 11"));
        assertEquals(List.of("100"), column("SELECT id FROM gc"));
    }

    @Test
    @DisplayName("M-9: NO ACTION passes when the parent key exists again at statement end, RESTRICT does not")
    void noActionVersusRestrict() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, k INT UNIQUE)");
        st.execute("CREATE TABLE na (id INT PRIMARY KEY, pk INT REFERENCES p (k))");
        st.execute("CREATE TABLE r (id INT PRIMARY KEY, pk INT REFERENCES p (k) ON UPDATE RESTRICT ON DELETE RESTRICT)");
        st.executeUpdate("INSERT INTO p (id, k) VALUES (1, 6), (2, 5)");
        st.executeUpdate("INSERT INTO na (id, pk) VALUES (10, 6)");
        // key 6 leaves row 1 and arrives on row 2 within the statement
        assertEquals(2, st.executeUpdate("UPDATE p SET k = k + 1"));
        assertEquals(List.of("1:7", "2:6"), rows("SELECT id, k FROM p ORDER BY id"));
        assertUpdateState("23503", "DELETE FROM p WHERE id = 2");

        st.executeUpdate("DELETE FROM na");
        st.executeUpdate("INSERT INTO r (id, pk) VALUES (20, 7)");
        assertUpdateState("23503", "UPDATE p SET k = k + 1");
        assertUpdateState("23503", "DELETE FROM p WHERE id = 1");
        assertEquals(List.of("1:7", "2:6"), rows("SELECT id, k FROM p ORDER BY id"));
    }

    @Test
    @DisplayName("M-9: ALTER TABLE ADD FOREIGN KEY takes actions and JDBC metadata reports them")
    void alterAddForeignKeyAndMetadata() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pid INT)");
        st.execute("ALTER TABLE c ADD CONSTRAINT fk_c FOREIGN KEY (pid) REFERENCES p (id) ON DELETE CASCADE ON UPDATE SET NULL");
        st.executeUpdate("INSERT INTO p (id) VALUES (1), (2)");
        st.executeUpdate("INSERT INTO c (id, pid) VALUES (10, 1), (11, 2)");
        st.executeUpdate("DELETE FROM p WHERE id = 1");
        st.executeUpdate("UPDATE p SET id = 3 WHERE id = 2");
        assertEquals(List.of("11:null"), rows("SELECT id, pid FROM c"));

        DatabaseMetaData md = conn.getMetaData();
        try (ResultSet rs = md.getImportedKeys(null, null, "c")) {
            assertTrue(rs.next());
            assertEquals(DatabaseMetaData.importedKeySetNull, rs.getInt("UPDATE_RULE"));
            assertEquals(DatabaseMetaData.importedKeyCascade, rs.getInt("DELETE_RULE"));
        }
    }

    @Test
    @DisplayName("M-15: a new foreign key must target a primary key or single-column unique key (42830)")
    void foreignKeyTargetMustBeUnique() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, code INT, uq INT UNIQUE, a INT, b INT, UNIQUE (a))");
        assertUpdateState("42830", "CREATE TABLE c1 (x INT REFERENCES p (code))");
        assertUpdateState("42830", "CREATE TABLE c2 (x INT, FOREIGN KEY (x) REFERENCES p (code) ON DELETE CASCADE)");
        assertUpdateState("42830", "CREATE TABLE s (id INT PRIMARY KEY, code INT, up INT REFERENCES s (code))");
        st.execute("CREATE TABLE k (a INT, b INT, PRIMARY KEY (a, b))");
        assertUpdateState("42830", "CREATE TABLE kc (x INT REFERENCES k (a))");

        st.execute("CREATE TABLE c3 (x INT REFERENCES p (uq), y INT REFERENCES p (a), z INT REFERENCES p)");
        st.execute("CREATE TABLE s2 (id INT PRIMARY KEY, up INT REFERENCES s2 (id), alt INT UNIQUE, up2 INT REFERENCES s2 (alt))");
        assertUpdateState("42830", "ALTER TABLE c3 ADD FOREIGN KEY (x) REFERENCES p (code)");
        assertUpdateState("42830", "ALTER TABLE c3 ADD COLUMN w INT REFERENCES p (b)");
        st.execute("ALTER TABLE p ADD CONSTRAINT uq_b UNIQUE (b)");
        st.execute("ALTER TABLE c3 ADD COLUMN w INT REFERENCES p (b)");
    }

    @Test
    @DisplayName("M-15: a key another parent row still carries is not acted on (legacy catalog: the target has no unique key)")
    void nonUniqueParentKeyKeepsChildren() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, code INT)");
        st.execute("ALTER TABLE p ADD CONSTRAINT uq_code UNIQUE (code)");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pcode INT REFERENCES p (code) ON DELETE CASCADE ON UPDATE CASCADE)");
        st.execute("CREATE TABLE n (id INT PRIMARY KEY, pcode INT REFERENCES p (code) ON DELETE SET NULL)");
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        db.getCatalog().getTable("p").removeIndex("uq_code");
        db.getIndexesForTable("p").remove("uq_code");
        st.executeUpdate("INSERT INTO p (id, code) VALUES (1, 7), (2, 7), (3, 8)");
        st.executeUpdate("INSERT INTO c (id, pcode) VALUES (100, 7), (101, 8)");
        st.executeUpdate("INSERT INTO n (id, pcode) VALUES (200, 7)");

        assertEquals(1, st.executeUpdate("DELETE FROM p WHERE id = 1"));
        assertEquals(List.of("100:7", "101:8"), rows("SELECT id, pcode FROM c ORDER BY id"));
        assertEquals(List.of("200:7"), rows("SELECT id, pcode FROM n"));
        assertEquals(1, st.executeUpdate("UPDATE p SET code = 9 WHERE id = 3"));
        st.executeUpdate("INSERT INTO p (id, code) VALUES (4, 7)");
        assertEquals(1, st.executeUpdate("UPDATE p SET code = 6 WHERE id = 2"));
        assertEquals(List.of("100:7", "101:9"), rows("SELECT id, pcode FROM c ORDER BY id"));

        assertEquals(1, st.executeUpdate("DELETE FROM p WHERE id = 4"));
        assertEquals(List.of("101:9"), rows("SELECT id, pcode FROM c ORDER BY id"));
        assertEquals(List.of("200:null"), rows("SELECT id, pcode FROM n"));
    }

    @Test
    @DisplayName("CR3-2: DROP CONSTRAINT of the last unique key a foreign key references is 2BP01")
    void dropReferencedUniqueConstraintRefused() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, code INT, alt INT, CONSTRAINT uq_code UNIQUE (code))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pcode INT CONSTRAINT fk_c REFERENCES p (code) ON DELETE CASCADE)");
        st.execute("CREATE TABLE s (id INT PRIMARY KEY, k INT, up INT)");
        st.execute("ALTER TABLE s ADD CONSTRAINT uq_k UNIQUE (k)");
        st.execute("ALTER TABLE s ADD FOREIGN KEY (up) REFERENCES s (k)");

        assertUpdateState("2BP01", "ALTER TABLE p DROP CONSTRAINT uq_code");
        assertUpdateState("2BP01", "ALTER TABLE s DROP CONSTRAINT uq_k");
        st.executeUpdate("INSERT INTO p (id, code) VALUES (1, 7)");
        assertUpdateState("23505", "INSERT INTO p (id, code) VALUES (2, 7)");

        st.execute("ALTER TABLE p ADD CONSTRAINT uq_code2 UNIQUE (code)");
        st.execute("ALTER TABLE p DROP CONSTRAINT uq_code");
        assertUpdateState("2BP01", "ALTER TABLE p DROP CONSTRAINT uq_code2");
        st.execute("ALTER TABLE p ADD CONSTRAINT uq_alt UNIQUE (alt)");
        st.execute("ALTER TABLE p DROP CONSTRAINT uq_alt");
        st.execute("ALTER TABLE c DROP CONSTRAINT fk_c");
        st.execute("ALTER TABLE p DROP CONSTRAINT uq_code2");
        st.executeUpdate("INSERT INTO p (id, code) VALUES (2, 7)");
    }

    @Test
    @DisplayName("CR3-2: DROP INDEX of the last unique index a foreign key references is 2BP01")
    void dropReferencedUniqueIndexRefused() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, code INT)");
        st.execute("CREATE UNIQUE INDEX ux_code ON p (code)");
        st.execute("CREATE UNIQUE INDEX ux_id ON p (id)");
        st.execute("CREATE INDEX ix_code ON p (code)");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pcode INT REFERENCES p (code), pid INT REFERENCES p (id))");

        assertUpdateState("2BP01", "DROP INDEX ux_code");
        st.executeUpdate("INSERT INTO p (id, code) VALUES (1, 7)");
        assertUpdateState("23505", "INSERT INTO p (id, code) VALUES (2, 7)");
        st.execute("DROP INDEX ix_code");
        st.execute("DROP INDEX ux_id");
    }

    @Test
    @DisplayName("CR4-2: a valid composite foreign key is refused with 0A000 after the CR3-4 target checks, and leaves nothing behind")
    void compositeForeignKey() throws SQLException {
        st.execute("CREATE TABLE k (a INT, b INT, c INT, PRIMARY KEY (a, b), UNIQUE (b, c))");
        assertUpdateState("0A000", "CREATE TABLE kc (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (x, y) REFERENCES k (a, b) ON DELETE CASCADE)");
        assertUpdateState("0A000", "CREATE TABLE kc2 (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (x, y) REFERENCES k)");
        st.execute("CREATE TABLE kc3 (id INT PRIMARY KEY, x INT, y INT)");
        assertUpdateState("0A000", "ALTER TABLE kc3 ADD FOREIGN KEY (x, y) REFERENCES k (c, b)");
        assertUpdateState("0A000", "CREATE TABLE ks (a INT, b INT, pa INT, pb INT, PRIMARY KEY (a, b), FOREIGN KEY (pa, pb) REFERENCES ks (a, b))");
        assertUpdateState("42830", "CREATE TABLE bad (x INT, y INT, FOREIGN KEY (x, y) REFERENCES k (a, c))");
        assertUpdateState("42830", "CREATE TABLE bad (x INT, FOREIGN KEY (x) REFERENCES k (a, b))");
        assertUpdateState("42830", "CREATE TABLE bad (x INT, y INT, z INT, FOREIGN KEY (x, y, z) REFERENCES k)");
        assertUpdateState("42830", "ALTER TABLE kc3 ADD FOREIGN KEY (x, y) REFERENCES k (a, c)");
        assertUpdateState("42703", "CREATE TABLE bad (x INT, FOREIGN KEY (x, nope) REFERENCES k (a, b))");
        assertUpdateState("42703", "CREATE TABLE bad (x INT, y INT, FOREIGN KEY (x, y) REFERENCES k (a, nope))");

        st.execute("CREATE TABLE kc (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE ks (a INT)");
        st.executeUpdate("INSERT INTO k (a, b, c) VALUES (1, 1, 1), (2, 1, 2)");
        st.executeUpdate("INSERT INTO kc3 (id, x, y) VALUES (10, 1, 1), (11, 1, 99)");
        assertEquals(2, st.executeUpdate("DELETE FROM k"));
        assertEquals(List.of("10:1:1", "11:1:99"), rows("SELECT id, x, y FROM kc3 ORDER BY id"));
    }

    @Test
    @DisplayName("NEW-3: NOT NULL may follow REFERENCES and its actions; NOT DEFERRABLE still parses")
    void notNullAfterReferences() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE c1 (id INT PRIMARY KEY, pid INT REFERENCES p (id) NOT NULL)");
        st.execute("CREATE TABLE c2 (id INT PRIMARY KEY, pid INT REFERENCES p (id) ON DELETE CASCADE NOT NULL)");
        st.execute("CREATE TABLE c3 (id INT PRIMARY KEY, pid INT REFERENCES p (id) NOT DEFERRABLE NOT NULL)");
        st.executeUpdate("INSERT INTO p (id) VALUES (1)");
        for (String table : List.of("c1", "c2", "c3")) {
            assertUpdateState("23502", "INSERT INTO " + table + " (id, pid) VALUES (1, NULL)");
            st.executeUpdate("INSERT INTO " + table + " (id, pid) VALUES (1, 1)");
        }
        st.executeUpdate("DELETE FROM c1");
        st.executeUpdate("DELETE FROM c3");
        assertEquals(1, st.executeUpdate("DELETE FROM p WHERE id = 1"));
        assertEquals(List.of(), column("SELECT id FROM c2"));
    }

    @Test
    @DisplayName("NEW-1: a cascading DELETE write-locks the child before the parent, in name order")
    void cascadeLocksInSortedOrder() throws Exception {
        String lockUrl = TestDb.uniqueMemUrl();
        System.setProperty("seonsql.lockTimeoutMs", "1500");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        LockManager.LockHandle childRead = null;
        try (Connection writer = TestDb.connect(lockUrl); Statement ws = writer.createStatement()) {
            ws.execute("CREATE TABLE b_parent (id INT PRIMARY KEY)");
            ws.execute("CREATE TABLE a_child (id INT PRIMARY KEY, pid INT REFERENCES b_parent (id) ON DELETE CASCADE)");
            ws.executeUpdate("INSERT INTO b_parent (id) VALUES (1), (2)");
            ws.executeUpdate("INSERT INTO a_child (id, pid) VALUES (10, 1), (20, 2)");
            LockManager locks = writer.unwrap(SeonConnection.class).getDatabase().getLockManager();

            // given: a reader holds a_child and will need b_parent next (sorted order)
            childRead = locks.acquireRead("a_child");
            AtomicReference<Thread> worker = new AtomicReference<>();
            Future<Integer> delete = pool.submit(() -> {
                worker.set(Thread.currentThread());
                return ws.executeUpdate("DELETE FROM b_parent WHERE id = 1");
            });
            awaitBlocked(worker);

            // when
            locks.acquireRead("b_parent").release();
            childRead.release();
            childRead = null;

            // then
            assertEquals(1, delete.get(5, TimeUnit.SECONDS));
            try (ResultSet rs = ws.executeQuery("SELECT id FROM a_child")) {
                assertTrue(rs.next());
                assertEquals(20, rs.getInt(1));
            }
        } finally {
            if (childRead != null) {
                childRead.release();
            }
            pool.shutdownNow();
            System.clearProperty("seonsql.lockTimeoutMs");
            TestDb.closeDatabase(lockUrl);
        }
    }

    @Test
    @DisplayName("L-8: a SET DEFAULT target removed later in the same statement fails at statement end (23503)")
    void setDefaultTargetRemovedLater() throws SQLException {
        st.execute("CREATE TABLE g (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, g_id INT REFERENCES g (id) ON DELETE CASCADE)");
        st.execute("CREATE TABLE x (id INT PRIMARY KEY, g_id INT REFERENCES g (id) ON DELETE CASCADE)");
        st.execute("ALTER TABLE p ADD COLUMN x_id INT REFERENCES x (id) ON DELETE CASCADE");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, p_id INT DEFAULT 0 REFERENCES p (id) ON DELETE SET DEFAULT)");
        st.executeUpdate("INSERT INTO g (id) VALUES (1)");
        st.executeUpdate("INSERT INTO x (id, g_id) VALUES (5, 1)");
        st.executeUpdate("INSERT INTO p (id, g_id, x_id) VALUES (0, NULL, 5), (10, 1, NULL)");
        st.executeUpdate("INSERT INTO c (id, p_id) VALUES (100, 10)");

        assertUpdateState("23503", "DELETE FROM g WHERE id = 1");
        assertEquals(List.of("100:10"), rows("SELECT id, p_id FROM c"));
        assertEquals(List.of("0", "10"), column("SELECT id FROM p ORDER BY id"));
    }

    private static void awaitBlocked(AtomicReference<Thread> holder) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread thread = holder.get();
            if (thread != null && (thread.getState() == Thread.State.TIMED_WAITING || thread.getState() == Thread.State.WAITING)) {
                return;
            }
            Thread.sleep(5);
        }
        fail("thread never blocked on a lock");
    }

    private List<String> column(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append(':');
                    }
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private void assertUpdateState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.executeUpdate(sql));
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }
}

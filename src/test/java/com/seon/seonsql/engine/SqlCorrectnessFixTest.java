package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class SqlCorrectnessFixTest {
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
    @DisplayName("H-1: an aliased same-table subquery sees the outer row through the table name")
    void selfCorrelatedSubqueryResolvesOuterTableName() throws SQLException {
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, k INT, c INT)");
        st.executeUpdate("INSERT INTO t (id, k, c) VALUES (1, 7, 0), (2, 7, 0), (3, 8, 0)");

        assertEquals(List.of("2"), column("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM t t2 WHERE t2.k = t.k AND t2.id < t.id)"));
        assertEquals(1, st.executeUpdate("UPDATE t SET c = (SELECT COUNT(*) FROM t t2 WHERE t2.k = t.k) WHERE id = 3"));
        assertEquals(List.of("1"), column("SELECT c FROM t WHERE id = 3"));
        assertEquals(1, st.executeUpdate("DELETE FROM t WHERE EXISTS (SELECT 1 FROM t t2 WHERE t2.k = t.k AND t2.id < t.id)"));
        assertEquals(List.of("1", "3"), column("SELECT id FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("H-1: a correlated AVG over the same table compares per group, not against the whole table")
    void selfCorrelatedAverage() throws SQLException {
        st.execute("CREATE TABLE emp (id INT PRIMARY KEY, dept INT, sal INT)");
        st.executeUpdate("INSERT INTO emp (id, dept, sal) VALUES (1, 1, 10), (2, 1, 20), (3, 2, 100), (4, 2, 200)");
        assertEquals(List.of("2", "4"),
                column("SELECT id FROM emp WHERE sal > (SELECT AVG(sal) FROM emp e2 WHERE e2.dept = emp.dept) ORDER BY id"));
    }

    @Test
    @DisplayName("H-1: an alias hides the table name; CHECK still resolves table-qualified columns under an UPDATE alias")
    void aliasHidesTableName() throws SQLException {
        st.execute("CREATE TABLE ck (id INT PRIMARY KEY, v INT, CHECK (ck.v > 0))");
        st.executeUpdate("INSERT INTO ck (id, v) VALUES (1, 1)");
        assertState("42703", "SELECT ck.id FROM ck x");
        assertEquals(1, st.executeUpdate("UPDATE ck x SET v = 5 WHERE x.id = 1"));
        assertUpdateState("23514", "UPDATE ck x SET v = -1 WHERE x.id = 1");
        assertEquals(List.of("1:5"), rows("SELECT x.* FROM ck x"));
    }

    @Test
    @DisplayName("H-2: NULL [NOT] IN (empty subquery) is FALSE / TRUE; with rows it stays NULL")
    void nullLeftAgainstEmptySubquery() throws SQLException {
        st.execute("CREATE TABLE a (id INT PRIMARY KEY, v INT)");
        st.execute("CREATE TABLE b (id INT PRIMARY KEY, a_id INT, v INT)");
        st.executeUpdate("INSERT INTO a (id, v) VALUES (1, NULL), (2, NULL)");
        st.executeUpdate("INSERT INTO b (id, a_id, v) VALUES (10, 2, 3)");

        assertEquals(List.of("1"), column("SELECT id FROM a WHERE v NOT IN (SELECT v FROM b WHERE b.a_id = a.id) ORDER BY id"));
        assertEquals(List.of(), column("SELECT id FROM a WHERE v IN (SELECT v FROM b WHERE b.a_id = a.id)"));
        assertEquals(List.of("1:false", "2:null"), rows("SELECT id, v IN (SELECT v FROM b WHERE b.a_id = a.id) FROM a ORDER BY id"));
    }

    @Test
    @DisplayName("H-3/M-10: LIMIT and OFFSET beyond the int range clamp instead of failing")
    void hugeLimitAndOffset() throws SQLException {
        st.execute("CREATE TABLE o (id INT PRIMARY KEY)");
        st.executeUpdate("INSERT INTO o (id) VALUES (1), (2), (3)");
        assertEquals(List.of("2", "3"), column("SELECT id FROM o ORDER BY id LIMIT 2147483647 OFFSET 1"));
        assertEquals(List.of("1", "2", "3"), column("SELECT id FROM o ORDER BY id LIMIT 9223372036854775807"));
        assertEquals(List.of(), column("SELECT id FROM o ORDER BY id LIMIT 5 OFFSET 99999999999999999999"));
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM o ORDER BY id LIMIT ? OFFSET ?")) {
            ps.setLong(1, Long.MAX_VALUE);
            ps.setLong(2, 2);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                assertEquals(List.of("3"), out);
            }
        }
    }

    @Test
    @DisplayName("SH-1: pathological LIKE patterns finish in linear-ish time")
    void likeHasNoCatastrophicBacktracking() throws SQLException {
        st.execute("CREATE TABLE s (id INT PRIMARY KEY, v VARCHAR(20000))");
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO s (id, v) VALUES (?, ?)")) {
            ps.setInt(1, 1);
            ps.setString(2, "a".repeat(40));
            ps.executeUpdate();
            ps.setInt(1, 2);
            ps.setString(2, "a".repeat(10000));
            ps.executeUpdate();
        }
        String evil = "%a".repeat(14) + "%b";
        assertTimeout(Duration.ofSeconds(5), () -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM s WHERE v LIKE ?")) {
                ps.setString(1, evil);
                try (ResultSet rs = ps.executeQuery()) {
                    assertEquals(false, rs.next());
                }
            }
        });
    }

    @Test
    @DisplayName("SH-1: LIKE semantics kept - wildcards, ESCAPE, ILIKE, merged %")
    void likeSemantics() throws SQLException {
        assertEquals(List.of("true:true:false:true"), rows("SELECT 'a%b' LIKE 'a!%b' ESCAPE '!', 'abc' LIKE 'a_c',"
                + " 'axb' LIKE 'a!%b' ESCAPE '!', 'ABC' ILIKE 'a%%c'"));
        assertEquals(List.of("true:false:true:false"), rows("SELECT '' LIKE '', 'x' LIKE '', 'mississippi' LIKE '%iss%ppi',"
                + " 'mississippi' LIKE 'm%iss%z%'"));
        assertEquals(List.of("true:false"), rows("SELECT 'ab_c' LIKE 'ab\\_c' ESCAPE '\\', 'abxc' LIKE 'ab\\_c' ESCAPE '\\'"));
    }

    @Test
    @DisplayName("SH-2: DECIMAL magnitudes beyond 10^1000 are 22003 at every entry point")
    void decimalExponentIsBounded() throws SQLException {
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, price DECIMAL(10,2), free DECIMAL)");
        assertState("22003", "SELECT 1e999999999 + 1");
        assertState("22003", "SELECT CAST('1e-999999999' AS INT)");
        assertState("22003", "SELECT CAST('1e999999999' AS DECIMAL)");
        assertUpdateState("22003", "INSERT INTO p (id, price) VALUES (1, 1e500000000)");
        assertUpdateState("22003", "INSERT INTO p (id, free) VALUES (2, '1e-999999999')");
        SQLException e = assertThrows(SQLException.class, () -> {
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO p (id, price) VALUES (3, ?)")) {
                ps.setBigDecimal(1, new BigDecimal("1e500000000"));
                ps.executeUpdate();
            }
        });
        assertEquals("22003", e.getSQLState());
        assertEquals(1, st.executeUpdate("INSERT INTO p (id, price, free) VALUES (4, 12.345, 1e900)"));
        assertEquals(List.of("12.35"), column("SELECT price FROM p WHERE id = 4"));
    }

    @Test
    @DisplayName("SM-2: numbers the parser cannot hold are SQL errors, also from prepareStatement")
    void parserNumberOverflow() throws SQLException {
        assertState("22003", "SELECT 1e99999999999");
        assertState("42000", "SELECT $99999999999");
        assertState("42000", "SELECT $0");
        SQLException e = assertThrows(SQLException.class, () -> conn.prepareStatement("SELECT $99999999999").close());
        assertEquals("42000", e.getSQLState());
        assertUpdateState("42000", "CREATE TABLE big (v VARCHAR(99999999999))");
    }

    @Test
    @DisplayName("SM-1: deep nesting is 54001, a long flat chain never escapes as StackOverflowError")
    void nestingDepthIsBounded() throws SQLException {
        assertState("54001", "SELECT " + "(".repeat(500) + "1" + ")".repeat(500));
        assertState("54001", "SELECT " + "NOT ".repeat(500) + "TRUE");
        assertState("54001", "SELECT " + "- ".repeat(500) + "1");
        assertEquals(List.of("1"), column("SELECT " + "(".repeat(150) + "1" + ")".repeat(150)));
        Executable longChain = () -> {
            try (ResultSet rs = st.executeQuery("SELECT 1" + " + 1".repeat(200000))) {
                rs.next();
            }
        };
        try {
            longChain.execute();
        } catch (SQLException expected) {
            assertEquals("54001", expected.getSQLState());
        } catch (Throwable t) {
            throw new AssertionError("expected a result or SQLException 54001", t);
        }
    }

    @Test
    @DisplayName("M-7: a cross-type constant never probes an index whose order differs from the scan comparison")
    void crossTypeProbeFallsBackToScan() throws SQLException {
        st.execute("CREATE TABLE vi (id INT PRIMARY KEY, v VARCHAR(10), d DATE)");
        st.execute("CREATE INDEX i_v ON vi (v)");
        st.execute("CREATE INDEX i_d ON vi (d)");
        st.executeUpdate("INSERT INTO vi (id, v, d) VALUES (1, '10', '2020-01-01'), (2, '9', '2019-12-31')");
        assertEquals(List.of("1", "2"), column("SELECT id FROM vi WHERE v > 5 ORDER BY id"));
        assertEquals(List.of("1", "2"), column("SELECT id FROM vi WHERE d < CAST('2020-01-01 10:00:00' AS TIMESTAMP) ORDER BY id"));
        assertEquals(List.of("1"), column("SELECT id FROM vi WHERE v = '10'"));
    }

    @Test
    @DisplayName("M-4/M-5: ADD UNIQUE names never collide, explicit duplicates are 42710, DROP CONSTRAINT checks the name")
    void addUniqueAndDropConstraint() throws SQLException {
        st.execute("CREATE TABLE u (id INT PRIMARY KEY, a INT, b INT, c INT)");
        st.execute("ALTER TABLE u ADD UNIQUE (a)");
        st.execute("ALTER TABLE u ADD UNIQUE (b)");
        st.execute("ALTER TABLE u DROP CONSTRAINT __uq_alt_1");
        st.execute("ALTER TABLE u ADD UNIQUE (a)");
        st.executeUpdate("INSERT INTO u (id, a, b, c) VALUES (1, 1, 1, 7), (2, 2, 2, 7)");
        assertUpdateState("23505", "INSERT INTO u (id, a, b) VALUES (3, 1, 3)");
        assertUpdateState("23505", "INSERT INTO u (id, a, b) VALUES (4, 4, 1)");
        assertUpdateState("42710", "ALTER TABLE u ADD CONSTRAINT __uq_alt_2 UNIQUE (id)");
        assertUpdateState("23505", "ALTER TABLE u ADD CONSTRAINT uq_c UNIQUE (c)");
        st.executeUpdate("INSERT INTO u (id, a, b, c) VALUES (5, 5, 5, 7)");
        assertUpdateState("42704", "ALTER TABLE u DROP CONSTRAINT nope");
        st.execute("ALTER TABLE u DROP CONSTRAINT IF EXISTS nope");
        assertUpdateState("0A000", "ALTER TABLE u ALTER COLUMN a SET NOT NULL");
        assertUpdateState("0A000", "ALTER TABLE u RENAME TO u2");
    }

    @Test
    @DisplayName("M-6/M-9: CREATE TABLE rejects constraints on unknown columns; every referential action parses")
    void createTableValidation() throws SQLException {
        assertUpdateState("42703", "CREATE TABLE bad1 (a INT, PRIMARY KEY (b))");
        assertUpdateState("42703", "CREATE TABLE bad2 (a INT, UNIQUE (c))");
        st.execute("CREATE TABLE par (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE ok1 (id INT PRIMARY KEY, p INT REFERENCES par (id) ON DELETE RESTRICT ON UPDATE NO ACTION)");
        st.execute("CREATE TABLE ok2 (id INT PRIMARY KEY, p INT REFERENCES par (id) ON DELETE CASCADE ON UPDATE SET NULL)");
        st.execute("CREATE TABLE ok3 (id INT PRIMARY KEY, p INT DEFAULT 0, FOREIGN KEY (p) REFERENCES par (id) ON DELETE SET DEFAULT)");
        assertUpdateState("42000", "CREATE TABLE bad3 (id INT PRIMARY KEY, p INT REFERENCES par (id) ON DELETE CASCADE ON DELETE SET NULL)");
    }

    @Test
    @DisplayName("M-3: a self-referencing FK is checked per statement; a whole tree can be inserted and deleted")
    void selfReferencingForeignKey() throws SQLException {
        st.execute("CREATE TABLE cat (id INT PRIMARY KEY, parent_id INT REFERENCES cat (id))");
        st.executeUpdate("INSERT INTO cat (id, parent_id) VALUES (1, NULL), (2, 1), (3, 2)");
        st.executeUpdate("INSERT INTO cat (id, parent_id) VALUES (4, 4)");
        st.executeUpdate("INSERT INTO cat (id, parent_id) VALUES (5, 6), (6, 5)");
        assertUpdateState("23503", "INSERT INTO cat (id, parent_id) VALUES (7, 99)");
        assertUpdateState("23503", "DELETE FROM cat WHERE id = 1");
        assertEquals(List.of("6"), column("SELECT COUNT(*) FROM cat"));
        assertEquals(6, st.executeUpdate("DELETE FROM cat"));
    }

    @Test
    @DisplayName("PH-1/PM-4: parent DELETE/UPDATE against an unindexed child FK column stays correct")
    void parentChecksAgainstUnindexedChild() throws SQLException {
        st.execute("CREATE TABLE parent (id INT PRIMARY KEY, name VARCHAR(10))");
        st.execute("CREATE TABLE child (id INT PRIMARY KEY, p_id INT REFERENCES parent (id), note VARCHAR(10))");
        st.executeUpdate("INSERT INTO parent (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        st.executeUpdate("INSERT INTO child (id, p_id, note) VALUES (10, 1, 'x'), (11, 2, 'y')");
        assertEquals(1, st.executeUpdate("DELETE FROM parent WHERE id = 3"));
        assertUpdateState("23503", "DELETE FROM parent");
        assertUpdateState("23503", "UPDATE parent SET id = id + 100");
        assertEquals(2, st.executeUpdate("UPDATE parent SET name = 'z'"));
        assertEquals(2, st.executeUpdate("UPDATE child SET note = 'n'"));
        assertUpdateState("23503", "UPDATE child SET p_id = 3 WHERE id = 10");
        assertEquals(List.of("1", "2"), column("SELECT id FROM parent ORDER BY id"));
        assertUpdateState("2BP01", "ALTER TABLE child DROP COLUMN p_id");
    }

    @Test
    @DisplayName("M-1/M-2/M-11: CAST length and precision, SUM/AVG DISTINCT, GROUP BY position")
    void castAggregateAndGroupByPosition() throws SQLException {
        assertEquals(List.of("abc:12.35:ab"), rows("SELECT CAST('abcdef' AS VARCHAR(3)), CAST(12.345 AS NUMERIC(5,2)), CAST('ab' AS VARCHAR(5))"));
        assertState("22003", "SELECT CAST(12345.6 AS NUMERIC(5,2))");
        st.execute("CREATE TABLE g (id INT PRIMARY KEY, k INT, x INT)");
        st.executeUpdate("INSERT INTO g (id, k, x) VALUES (1, 1, 1), (2, 1, 1), (3, 1, 2), (4, 2, NULL), (5, 2, 4)");
        assertEquals(List.of("3:1.5:2:4"), rows("SELECT SUM(DISTINCT x), AVG(DISTINCT x), COUNT(DISTINCT x), SUM(x) FROM g WHERE k = 1"));
        assertEquals(List.of("1:3", "2:2"), rows("SELECT k, COUNT(*) FROM g GROUP BY 1 ORDER BY 1"));
        assertState("42000", "SELECT k, COUNT(*) FROM g GROUP BY 3");
        assertState("42803", "SELECT k, COUNT(*) FROM g GROUP BY 2");
    }

    @Test
    @DisplayName("V-W2/V-W3: ADD COLUMN rolls back in an explicit transaction; inline REFERENCES and IF NOT EXISTS")
    void addColumnRollbackAndReferences() throws SQLException {
        st.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE child (id INT PRIMARY KEY)");
        st.executeUpdate("INSERT INTO parent (id) VALUES (1)");
        st.executeUpdate("INSERT INTO child (id) VALUES (10)");
        conn.setAutoCommit(false);
        st.execute("ALTER TABLE child ADD COLUMN z INT DEFAULT 5");
        assertEquals(List.of("5"), column("SELECT z FROM child"));
        conn.rollback();
        conn.setAutoCommit(true);
        assertState("42703", "SELECT z FROM child");
        assertEquals(List.of("10"), column("SELECT id FROM child"));

        st.execute("ALTER TABLE child ADD COLUMN q INT REFERENCES parent (id)");
        st.execute("ALTER TABLE child ADD COLUMN IF NOT EXISTS q INT");
        st.executeUpdate("UPDATE child SET q = 1");
        assertUpdateState("23503", "UPDATE child SET q = 99");
        assertUpdateState("23503", "DELETE FROM parent");
    }

    @Test
    @DisplayName("CR3-5: CONSTRAINT name UNIQUE in CREATE TABLE keeps its name across a reopen; a duplicate name is 42710")
    void namedUniqueInCreateTable(@TempDir Path dir) throws SQLException {
        String fileUrl = TestDb.fileUrl(dir, "named_uq");
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE u (id INT PRIMARY KEY, email VARCHAR(50), nick VARCHAR(20), CONSTRAINT uq_email UNIQUE (email), UNIQUE (nick))");
            s.execute("CREATE TABLE v (id INT PRIMARY KEY, a INT, b INT, CONSTRAINT uq_ab UNIQUE (a, b))");
            assertUpdateState(s, "42710", "CREATE TABLE w (a INT, b INT, CONSTRAINT dup UNIQUE (a), CONSTRAINT dup UNIQUE (b))");
            assertUpdateState(s, "42710", "CREATE TABLE w (a INT CONSTRAINT dup REFERENCES u (id), b INT, CONSTRAINT dup UNIQUE (b))");
            assertUpdateState(s, "42710", "CREATE TABLE w (a INT, CONSTRAINT dup CHECK (a > 0), CONSTRAINT dup UNIQUE (a))");
            s.executeUpdate("INSERT INTO u (id, email, nick) VALUES (1, 'a@x', 'n1')");
        }
        TestDb.closeDatabase(fileUrl);
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            assertUpdateState(s, "23505", "INSERT INTO u (id, email, nick) VALUES (2, 'a@x', 'n2')");
            s.execute("ALTER TABLE u DROP CONSTRAINT uq_email");
            s.executeUpdate("INSERT INTO u (id, email, nick) VALUES (2, 'a@x', 'n2')");
            assertUpdateState(s, "23505", "INSERT INTO u (id, email, nick) VALUES (3, 'b@x', 'n2')");
            s.execute("ALTER TABLE u DROP CONSTRAINT __uq_tbl_2");
            s.executeUpdate("INSERT INTO u (id, email, nick) VALUES (3, 'b@x', 'n2')");
            s.execute("ALTER TABLE v DROP CONSTRAINT uq_ab");
        }
        TestDb.closeDatabase(fileUrl);
    }

    @Test
    @DisplayName("CR4-1: a composite PRIMARY KEY (a, b) keeps the column-level UNIQUE on a, as a FK target and across a reopen")
    void compositePrimaryKeyKeepsColumnUnique(@TempDir Path dir) throws SQLException {
        String fileUrl = TestDb.fileUrl(dir, "pk_keeps_uq");
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (a INT UNIQUE, b INT)");
            s.executeUpdate("INSERT INTO t (a, b) VALUES (1, 1)");
            s.execute("ALTER TABLE t ADD PRIMARY KEY (a, b)");
            assertUpdateState(s, "23505", "INSERT INTO t (a, b) VALUES (1, 2)");
            s.execute("CREATE TABLE c1 (id INT PRIMARY KEY, ta INT REFERENCES t (a))");
            s.executeUpdate("INSERT INTO c1 (id, ta) VALUES (1, 1)");
            assertUpdateState(s, "23503", "INSERT INTO c1 (id, ta) VALUES (2, 9)");
            s.execute("CREATE TABLE t2 (a INT UNIQUE, b INT, PRIMARY KEY (a, b))");
            s.executeUpdate("INSERT INTO t2 (a, b) VALUES (1, 1)");
            assertUpdateState(s, "23505", "INSERT INTO t2 (a, b) VALUES (1, 2)");
        }
        TestDb.closeDatabase(fileUrl);
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            assertUpdateState(s, "23505", "INSERT INTO t (a, b) VALUES (1, 3)");
            assertUpdateState(s, "23505", "INSERT INTO t2 (a, b) VALUES (1, 3)");
            s.executeUpdate("INSERT INTO t (a, b) VALUES (2, 1)");
            s.execute("CREATE TABLE c2 (id INT PRIMARY KEY, ta INT REFERENCES t (a))");
            assertUpdateState(s, "23503", "DELETE FROM t WHERE a = 1");
        }
        TestDb.closeDatabase(fileUrl);
    }

    @Test
    @DisplayName("CR5-1: q.* whose qualifier names no FROM item fails with 42P01 instead of returning zero columns")
    void qualifiedStarNeedsMatchingFromItem() throws SQLException {
        st.execute("CREATE TABLE qs (id INT PRIMARY KEY, v INT)");
        st.executeUpdate("INSERT INTO qs (id, v) VALUES (1, 10)");
        assertState("42P01", "SELECT qs.* FROM qs x");
        assertState("42P01", "SELECT nope.* FROM qs");
        assertState("42P01", "SELECT x.id, qs.* FROM qs x");
        assertEquals(List.of("1:10"), rows("SELECT x.* FROM qs x"));
        assertEquals(List.of("1:10"), rows("SELECT qs.* FROM qs"));
        assertEquals(List.of("1:10"), rows("SELECT * FROM qs x"));
    }

    @Test
    @DisplayName("CR5-2: a self-referencing FK to one column of a composite PK is 42830; UNIQUE or a single-column PK is a key")
    void selfReferenceNeedsWholeKey() throws SQLException {
        assertUpdateState("42830", "CREATE TABLE sr1 (a INT, b INT, pa INT REFERENCES sr1(a), PRIMARY KEY (a, b))");
        st.execute("CREATE TABLE sr3 (a INT PRIMARY KEY, pa INT REFERENCES sr3(a))");
        st.execute("CREATE TABLE sr4 (a INT UNIQUE, b INT, pa INT REFERENCES sr4(a), PRIMARY KEY (a, b))");
        st.executeUpdate("INSERT INTO sr4 (a, b, pa) VALUES (1, 1, NULL)");
        st.executeUpdate("INSERT INTO sr4 (a, b, pa) VALUES (2, 1, 1)");
        assertUpdateState("23503", "INSERT INTO sr4 (a, b, pa) VALUES (3, 1, 9)");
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

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> {
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    rs.getObject(1);
                }
            }
        });
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    private void assertUpdateState(String expected, String sql) {
        assertUpdateState(st, expected, sql);
    }

    private static void assertUpdateState(Statement target, String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> target.executeUpdate(sql));
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }
}

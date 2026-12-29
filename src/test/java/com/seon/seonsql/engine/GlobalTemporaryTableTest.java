package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Global temporary tables, with the statements Hibernate sends for bulk changes of joined tables. */
@Timeout(60)
class GlobalTemporaryTableTest {
    private static final String CREATE_HT = "create global temporary table HT_Owner(id bigint not null, primary key (id)) transactional";
    private static final String CREATE_HTE = "create global temporary table HTE_Sub(extra integer, rn_ integer not null, id bigint,"
            + " name varchar(5), primary key (rn_)) transactional";

    @TempDir
    Path dir;

    private String url;
    private Connection conn;
    private Connection other;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        conn = TestDb.connect(url);
        other = TestDb.connect(url);
        st = conn.createStatement();
        st.execute(CREATE_HT);
        st.execute(CREATE_HTE);
        st.execute("create table Owner (id bigint primary key, name varchar(20))");
        st.execute("insert into Owner (id, name) values (1, 'a'), (2, 'b'), (3, 'c')");
        conn.setAutoCommit(false);
        other.setAutoCommit(false);
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        other.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("the statements of a bulk change and of a bulk insert see the rows of their transaction")
    void hibernateStatements() throws SQLException {
        assertEquals(2, st.executeUpdate("insert into HT_Owner(id) values (1), (3)"));
        assertEquals(2, st.executeUpdate("update Owner o1_0 set name='z' where id in (select temptable_.id from HT_Owner temptable_)"));
        assertEquals("1:z,2:b,3:z", rows(conn, "select id, name from Owner order by id"));
        assertEquals("3:z,1:z", rows(conn, "select o.id, o.name from Owner o join HT_Owner t on t.id = o.id order by o.id desc"));
        assertEquals("1:null,2:b", rows(conn, "select t.id, o.name from HT_Owner t left join Owner o on o.id = t.id and o.name = 'b'"
                + " where t.id = 1 union all select o.id, o.name from Owner o where not exists (select 1 from HT_Owner t where t.id = o.id)"));
        assertEquals("2", rows(conn, "select (select count(*) from HT_Owner) from Owner where id = 2"));
        assertEquals(2, st.executeUpdate("delete from Owner to_delete_ where to_delete_.id in (select temptable_.id from HT_Owner temptable_)"));
        assertEquals(2, st.executeUpdate("delete from HT_Owner"));
        assertEquals("", rows(conn, "select id from HT_Owner"));

        try (PreparedStatement insert = conn.prepareStatement("insert into HTE_Sub(name,extra,id,rn_) values ('a',1,?,1), ('b',2,?,2)");
             PreparedStatement update = conn.prepareStatement("update HTE_Sub hte_tmp set id=? where rn_=?")) {
            insert.setNull(1, java.sql.Types.BIGINT);
            insert.setNull(2, java.sql.Types.BIGINT);
            assertEquals(2, insert.executeUpdate());
            for (int rn : List.of(1, 2, 3)) {
                update.setLong(1, 100 + rn);
                update.setInt(2, rn);
                assertEquals(rn < 3 ? 1 : 0, update.executeUpdate());
            }
        }
        assertEquals("1,2", rows(conn, "select rn_ from HTE_Sub"));
        assertEquals("a:101,b:102", rows(conn, "select hte_tmp.name,hte_tmp.id from HTE_Sub hte_tmp"));
        assertEquals("b:2:2:102", rows(conn, "select * from HTE_Sub where rn_ = 2").replaceAll("^(\\d+):(\\d+):(\\d+):(\\w+)$", "$4:$1:$2:$3"));
    }

    @Test
    @DisplayName("an identity column numbers the rows of each transaction")
    void identity() throws SQLException {
        st.execute("create global temporary table HTE_Id(version integer, HTE_IDENTITY bigint generated by default as identity,"
                + " id bigint, primary key (HTE_IDENTITY)) transactional");
        st.executeUpdate("insert into HTE_Id(version) values (5), (6)", Statement.RETURN_GENERATED_KEYS);
        try (ResultSet keys = st.getGeneratedKeys()) {
            assertTrue(keys.next());
            assertEquals(1, keys.getLong(1));
        }
        st.executeUpdate("insert into HTE_Id(version, HTE_IDENTITY) values (7, 10), (8, default)");
        assertEquals("1,2,10,11", rows(conn, "select HTE_IDENTITY from HTE_Id hte_tmp order by HTE_IDENTITY"));
        assertEquals("6", rows(conn, "select hte_tmp.version from HTE_Id hte_tmp where HTE_IDENTITY=2"));
        assertEquals("", rows(other, "select version from HTE_Id"));
    }

    @Test
    @DisplayName("two transactions use the same keys, and neither waits for the other or sees its rows")
    void separateTransactions() throws SQLException {
        try (Statement second = other.createStatement()) {
            st.executeUpdate("insert into HT_Owner(id) values (1), (2)");
            second.executeUpdate("insert into HT_Owner(id) values (2), (3), (4)");
            assertEquals("1,2", rows(conn, "select id from HT_Owner"));
            assertEquals("2,3,4", rows(other, "select id from HT_Owner"));
            second.executeUpdate("delete from HT_Owner");
            assertEquals("1,2", rows(conn, "select id from HT_Owner"));
        }
    }

    @Test
    @DisplayName("many threads fill and empty the same table while others drop and create one")
    void concurrentUse() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> work = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                int thread = t;
                work.add(pool.submit(() -> {
                    start.await();
                    try (Connection mine = TestDb.connect(url); Statement own = mine.createStatement()) {
                        mine.setAutoCommit(false);
                        for (int round = 0; round < 200; round++) {
                            int count = thread + 1 + round % 3;
                            own.executeUpdate("insert into HT_Owner(id) values " + IntStream.range(0, count).mapToObj(i -> "(" + i + ")")
                                    .reduce((a, b) -> a + "," + b).orElseThrow());
                            assertEquals(String.valueOf(count), rows(mine, "select count(*) from HT_Owner"));
                            if (round % 2 == 0) {
                                mine.commit();
                            } else {
                                own.executeUpdate("delete from HT_Owner");
                            }
                        }
                    }
                    return null;
                }));
            }
            work.add(pool.submit(() -> {
                start.await();
                try (Connection mine = TestDb.connect(url); Statement own = mine.createStatement()) {
                    for (int round = 0; round < 200; round++) {
                        own.execute("drop table HTE_Sub");
                        own.execute(CREATE_HTE);
                    }
                }
                return null;
            }));
            start.countDown();
            for (Future<?> each : work) {
                each.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a table dropped and created again by another connection starts empty and keeps no key of the old one")
    void droppedWhileInUse() throws SQLException {
        st.executeUpdate("insert into HT_Owner(id) values (1)");
        try (Statement second = other.createStatement()) {
            second.execute("drop table HT_Owner");
            assertEquals("42P01", assertThrows(SQLException.class, () -> rows(conn, "select id from HT_Owner")).getSQLState());
            second.execute(CREATE_HT);
        }
        assertEquals("", rows(conn, "select id from HT_Owner"));
        assertEquals(1, st.executeUpdate("insert into HT_Owner(id) values (1)"));
        conn.commit();
    }

    @Test
    @DisplayName("commit, rollback, autocommit and close leave no rows")
    void rowsEndWithTheTransaction() throws SQLException {
        st.executeUpdate("insert into HT_Owner(id) values (1)");
        conn.commit();
        assertEquals("", rows(conn, "select id from HT_Owner"));
        st.executeUpdate("insert into HT_Owner(id) values (1)");
        conn.rollback();
        assertEquals("", rows(conn, "select id from HT_Owner"));
        st.executeUpdate("insert into HT_Owner(id) values (1)");
        conn.setAutoCommit(true);
        assertEquals("", rows(conn, "select id from HT_Owner"));
        assertEquals(1, st.executeUpdate("insert into HT_Owner(id) values (1)"));
        assertEquals("", rows(conn, "select id from HT_Owner"));
        conn.setAutoCommit(false);
        st.executeUpdate("insert into HT_Owner(id) values (1)");
        conn.close();
        assertEquals("", rows(other, "select id from HT_Owner"));
    }

    @Test
    @DisplayName("a failed statement takes back only its own changes")
    void failedStatement() throws SQLException {
        st.executeUpdate("insert into HTE_Sub(rn_, name) values (1, 'a'), (2, 'b'), (3, 'c')");
        assertState("23505", "insert into HTE_Sub(rn_, name) values (4, 'd'), (2, 'x')");
        assertState("23505", "insert into HTE_Sub(rn_, name) values (4, 'd'), (4, 'x')");
        assertState("23505", "update HTE_Sub set rn_ = 3, name = 'x' where rn_ = 1");
        assertState("23505", "update HTE_Sub set rn_ = 9");
        assertState("22001", "update HTE_Sub set name = name || case when rn_ = 3 then 'too long' else 'x' end");
        assertEquals("1:a,2:b,3:c", rows(conn, "select rn_, name from HTE_Sub"));
        assertEquals("b", rows(conn, "select name from HTE_Sub where rn_ = 2"));
        assertEquals(3, st.executeUpdate("update HTE_Sub set rn_ = rn_ + 1"));
        assertEquals("a,b", rows(conn, "select name from HTE_Sub where rn_ = 2") + "," + rows(conn, "select name from HTE_Sub where rn_ = 3"));
        assertEquals(1, st.executeUpdate("insert into HTE_Sub(rn_, name) values (1, 'n')"));
    }

    @Test
    @DisplayName("ROLLBACK TO takes back the changes since the savepoint, also those that emptied the table")
    void savepoints() throws SQLException {
        Savepoint empty = conn.setSavepoint();
        st.executeUpdate("insert into HTE_Sub(rn_, name) values (1, 'a'), (2, 'b')");
        Savepoint two = conn.setSavepoint();
        st.executeUpdate("update HTE_Sub set name = 'x', rn_ = 3 - rn_");
        st.executeUpdate("delete from HTE_Sub");
        st.executeUpdate("insert into HTE_Sub(rn_, name) values (1, 'new')");
        st.executeUpdate("insert into Owner(id, name) values (4, 'd')");
        assertState("23505", "insert into HTE_Sub(rn_) values (7), (1)");
        conn.rollback(two);
        assertEquals("1:a,2:b", rows(conn, "select rn_, name from HTE_Sub"));
        assertEquals("a", rows(conn, "select name from HTE_Sub where rn_ = 1"));
        assertEquals("3", rows(conn, "select count(*) from Owner"));
        st.executeUpdate("delete from HTE_Sub where rn_ = 1");
        conn.releaseSavepoint(two);
        st.executeUpdate("insert into HTE_Sub(rn_) values (1)");
        conn.rollback(empty);
        assertEquals("", rows(conn, "select rn_ from HTE_Sub"));
        assertEquals(1, st.executeUpdate("insert into HTE_Sub(rn_) values (1)"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "23502|insert into HTE_Sub(name) values ('a')",
            "23502|update HTE_Sub set rn_ = null",
            "22001|insert into HTE_Sub(rn_, name) values (1, 'longer')",
            "42703|insert into HTE_Sub(rn_, nope) values (1, 2)",
            "42703|update HTE_Sub set nope = 1",
            "42703|select nope from HTE_Sub",
            "42000|insert into HTE_Sub(rn_, name) values (1)",
            "42P01|insert into HT_None(id) values (1)",
            "42P01|select * from Owner o join HT_None n on n.id = o.id",
    })
    @DisplayName("values and names are checked as in other tables")
    void checks(String state, String sql) throws SQLException {
        st.executeUpdate("insert into HTE_Sub(rn_, id) values (8, '42')");
        assertEquals("42", rows(conn, "select id from HTE_Sub where rn_ = '8'"));
        assertState(state, sql);
    }

    @Test
    @DisplayName("a duplicate key names the constraint like other tables do")
    void duplicateKeyMessage() throws SQLException {
        st.executeUpdate("insert into HT_Owner(id) values (7)");
        String temporary = assertThrows(SQLException.class, () -> st.executeUpdate("insert into HT_Owner(id) values (7)")).getMessage();
        String permanent = assertThrows(SQLException.class, () -> st.executeUpdate("insert into Owner(id) values (1)")).getMessage();
        assertEquals(permanent.replace("Owner", "HT_Owner").replace("1", "7"), temporary);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "42P07|create global temporary table ht_owner(id bigint)",
            "42P07|create global temporary table Owner(id bigint)",
            "42P07|create table HT_Owner(id bigint)",
            "0A000|create global temporary table t(id int unique)",
            "0A000|create global temporary table t(id int check (id > 0))",
            "0A000|create global temporary table t(id bigint references Owner(id))",
            "0A000|create table t(id bigint references HT_Owner(id))",
            "0A000|alter table HT_Owner add column x int",
            "0A000|create index ix on HT_Owner(id)",
            "42703|create global temporary table t(id int, primary key (nope))",
    })
    @DisplayName("names are taken once, and what a temporary table cannot have is refused")
    void definitions(String state, String sql) throws SQLException {
        assertState(state, sql);
        conn.rollback();
        st.execute("create table if not exists HT_Owner(other int)");
        st.execute("create global temporary table if not exists HT_Owner(other int) on commit delete rows transactional");
        assertEquals("", rows(conn, "select id from HT_Owner"));
        st.execute("drop table HT_Owner");
        st.execute("drop table if exists HT_Owner cascade");
        assertState("42P01", "drop table HT_Owner");
        conn.rollback();
        st.execute("create table HT_Owner(id int)");
        conn.rollback();
        st.execute(CREATE_HT);
    }

    @Test
    @DisplayName("keys of several columns, and tables without one")
    void otherKeys() throws SQLException {
        st.execute("create global temporary table HT_Ck(no bigint not null, shop varchar(255) not null, primary key (no, shop)) transactional");
        st.execute("create global temporary table HT_Free(v int) transactional");
        st.execute("create table Ck(no bigint, shop varchar(20), memo varchar(20), primary key (no, shop))");
        st.executeUpdate("insert into Ck(no, shop) values (1, 'a'), (1, 'b'), (2, 'a')");
        st.executeUpdate("insert into HT_Ck(no, shop) values (1, 'b'), (2, 'a')");
        assertState("23505", "insert into HT_Ck(no, shop) values (1, 'b')");
        assertEquals(1, st.executeUpdate("update HT_Ck set shop = 'c' where shop = 'a' and no = 2"));
        assertEquals("2:c", rows(conn, "select no, shop from HT_Ck where no = 2 and shop = 'c'"));
        assertEquals(1, st.executeUpdate("update Ck set memo='k' where (no,shop) in (select temptable_.no,temptable_.shop from HT_Ck temptable_)"));
        assertEquals("1:b", rows(conn, "select no, shop from Ck where memo = 'k'"));
        st.executeUpdate("insert into HT_Free values (1), (1), (null)");
        assertEquals(2, st.executeUpdate("delete from HT_Free where v = 1"));
        assertEquals("null", rows(conn, "select v from HT_Free for update"));
    }

    @Test
    @DisplayName("a change of temporary rows takes no writer permit, which DDL would wait for")
    void takesNoWriterPermit() throws SQLException {
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        Transaction tx = db.beginTransaction();
        EngineTestSupport.exec(db, tx, "insert into HT_Owner(id) values (1)");
        EngineTestSupport.exec(db, tx, "update HT_Owner set id = 2");
        EngineTestSupport.exec(db, tx, "delete from HT_Owner");
        EngineTestSupport.exec(db, tx, "create global temporary table HT_New(id int)");
        EngineTestSupport.exec(db, tx, "drop table HT_New");
        assertFalse(tx.isWriter());
        db.rollback(tx);
    }

    @Test
    @DisplayName("rows that are computed already are added as INSERT VALUES adds them")
    void insertRows() throws SQLException {
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        Transaction tx = db.beginTransaction();
        db.beginStatement(tx);
        QueryResult result = TempTables.insertRows(db.tempTables.find("hte_sub"), List.of("name", "rn_"),
                List.of(new Value[] {Value.ofVarchar("a"), Value.ofBigInt(1)}, new Value[] {null, Value.ofVarchar("2")}), tx);
        db.endStatement(tx, true);
        assertEquals(2, result.getUpdateCount());
        assertEquals("a:1,null:2", EngineTestSupport.exec(db, tx, "select name, rn_ from HTE_Sub").getRows().stream()
                .map(row -> row[0] + ":" + row[1]).reduce((a, b) -> a + "," + b).orElseThrow().replace("NULL", "null"));
        db.rollback(tx);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("the rows count against the limit for joins, and a savepoint makes the older ones count too")
    void memoryLimit(boolean hasSavepoint) throws SQLException {
        System.setProperty("seonsql.maxJoinMb", "1");
        try {
            st.executeUpdate("insert into HT_Owner(id) values (0)");
            if (hasSavepoint) {
                conn.setSavepoint();
            }
            String all = IntStream.range(1, 5000).mapToObj(i -> "(" + i + ")").reduce((a, b) -> a + "," + b).orElseThrow();
            for (int i = 0; i < 20 && !hasSavepoint; i++) {
                st.executeUpdate("insert into HT_Owner(id) values " + all);
                st.executeUpdate("delete from HT_Owner where id > 0");
            }
            assertState("53200", hasSavepoint, all);
            assertEquals("0", rows(conn, "select min(id) from HT_Owner"));
        } finally {
            System.clearProperty("seonsql.maxJoinMb");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select id, repeat('x', 4000 + 1 / (1000 - id)), null from Doc",
            "select id, null, cast(repeat('x', 4000 + 1 / (1000 - id)) as varbinary) from Doc",
            "select id, body, null from Doc where 1 / (1000 - id) >= 0",
            "select id, body, null from Doc where 1 / (1000 - id) >= 0 limit 2000",
            "select id, body || (1 / (1000 - id)), null from (select id, body from Doc union all select 0, 'a') d",
            "select row_number() over (order by id), repeat('x', 4000 + 1 / (1000 - id)), null from Doc",
            "select id, repeat(max(body), 1 / (1000 - id) + 1), null from Doc group by id"})
    @DisplayName("INSERT .. SELECT stops at the limit before it has read the last row, whose value would fail")
    void sourceStopsAtLimit(String source) throws SQLException {
        createDocuments();
        System.setProperty("seonsql.maxJoinMb", "1");
        try {
            assertState("53200", "insert into HT_Doc(id, body, data) " + source);
            assertEquals("0", rows(conn, "select count(*) from HT_Doc"));
            assertEquals(20, st.executeUpdate("insert into HT_Doc(id, body, data) select id, body, null from Doc where id <= 20"));
        } finally {
            System.clearProperty("seonsql.maxJoinMb");
        }
    }

    @Test
    @DisplayName("text and bytes count against the limit, and stop to count once they are changed, deleted or taken back")
    void memoryOfValues() throws SQLException {
        createDocuments();
        String insert = "insert into HT_Doc(id, body, data) select id, body, null from Doc where id <= 80";
        String bytes = "insert into HT_Doc(id, data) select id + 1000, cast(repeat('x', 4000) as varbinary) from Doc where id <= 80";
        System.setProperty("seonsql.maxJoinMb", "1");
        try {
            for (int i = 0; i < 5; i++) {
                Savepoint savepoint = conn.setSavepoint();
                assertEquals(80, st.executeUpdate(insert));
                assertEquals(80, st.executeUpdate(bytes));
                assertState("53200", bytes.replace("1000", "2000"));
                assertState("53200", insert.replace("select id", "select id + 100"));
                assertState("53200", "update HT_Doc set body = body || 'y'");
                assertState("23505", "insert into HT_Doc(id, body) values (500, '" + "z".repeat(4000) + "'), (1, 'a')");
                conn.rollback(savepoint);
                conn.releaseSavepoint(savepoint);
            }
            for (int i = 0; i < 5; i++) {
                assertEquals(80, st.executeUpdate(insert));
                assertState("53200", insert.replace("select id", "select id + 100"));
                assertState("23505", "insert into HT_Doc(id, body) values (500, '" + "z".repeat(4000) + "'), (1, 'a')");
                assertEquals(80, st.executeUpdate("update HT_Doc set body = 'y'"));
                assertEquals(80, st.executeUpdate(insert.replace("select id", "select id + 100")));
                assertState("53200", insert.replace("select id", "select id + 200"));
                assertEquals(160, st.executeUpdate("delete from HT_Doc"));
            }
            StringJoiner values = new StringJoiner(",");
            IntStream.range(0, 400).forEach(i -> values.add("(" + i + ", repeat('x', 4000))"));
            assertState("53200", "insert into HT_Doc(id, body) values " + values);
        } finally {
            System.clearProperty("seonsql.maxJoinMb");
        }
    }

    @Test
    @DisplayName("the counted memory is exactly that of the rows, whatever was changed or taken back before")
    void countedMemory() {
        try (SeonDatabase db = new SeonDatabase("temporary_counted", null, 64)) {
            // given
            EngineTestSupport.autocommit(db, "create global temporary table ht(id int primary key, body varchar(50), data varbinary(50))");
            Transaction tx = db.beginTransaction();
            EngineTestSupport.exec(db, tx, "insert into ht values (1, 'abcd', X'010203'), (2, null, null)");
            long row = QueryExecutor.JoinOutput.rowBytes(3);
            assertEquals(2 * row + 2 * 4 + 3, tx.openTempRows().heldBytes());

            // when, then
            assertThrows(RuntimeException.class, () -> EngineTestSupport.exec(db, tx, "insert into ht values (3, 'abc', null), (1, 'a', null)"));
            assertThrows(RuntimeException.class, () -> EngineTestSupport.exec(db, tx, "update ht set body = 'abcdef', id = 5"));
            assertEquals(2 * row + 11, tx.openTempRows().heldBytes());
            tx.addUserSavepoint("a", 1);
            EngineTestSupport.exec(db, tx, "update ht set body = 'abcdef'");
            EngineTestSupport.exec(db, tx, "delete from ht where id = 1");
            EngineTestSupport.exec(db, tx, "insert into ht values (1, 'x', X'01')");
            assertEquals(6 * row + 11 + (2 * 12 + 3) + 3, tx.openTempRows().heldBytes());
            db.rollbackToSavepoint(tx, tx.getUserSavepoint(0));
            assertEquals(2 * row + 11, tx.openTempRows().heldBytes());
            tx.dropUserSavepoints(0);
            EngineTestSupport.exec(db, tx, "update ht set body = 'abcdef' where id = 1");
            assertEquals(2 * row + 12 + 3, tx.openTempRows().heldBytes());
            EngineTestSupport.exec(db, tx, "delete from ht");
            assertEquals(0, tx.openTempRows().heldBytes());
            db.rollback(tx);
        }
    }

    private void createDocuments() throws SQLException {
        st.execute("create table Doc (id int primary key, body varchar(4000))");
        StringJoiner values = new StringJoiner(",");
        IntStream.rangeClosed(1, 1000).forEach(i -> values.add("(" + i + ",'" + "b".repeat(4000) + "')"));
        st.execute("insert into Doc values " + values);
        conn.commit();
        st.execute("create global temporary table HT_Doc(id int primary key, body varchar(5000), data varbinary(5000))");
    }

    private void assertState(String state, boolean hasSavepoint, String all) {
        assertEquals(state, assertThrows(SQLException.class, () -> {
            for (int i = 0; i < 5; i++) {
                st.executeUpdate("insert into HT_Owner(id) values " + (hasSavepoint ? all : all.replace(")", i + "7)")));
                if (hasSavepoint) {
                    st.executeUpdate("delete from HT_Owner where id > 0");
                }
            }
        }).getSQLState());
    }

    @Test
    @DisplayName("metadata does not list them")
    void metadata() throws SQLException {
        conn.commit();
        try (ResultSet tables = conn.getMetaData().getTables(null, null, "%", null)) {
            StringJoiner names = new StringJoiner(",");
            while (tables.next()) {
                names.add(tables.getString("TABLE_NAME"));
            }
            assertEquals("owner", names.toString());
        }
    }

    @Test
    @DisplayName("a file database gets no byte of them, and after a crash they are gone")
    void leavesNoTrace() throws SQLException, IOException {
        Path file = dir.resolve("db");
        SeonDatabase db = new SeonDatabase("temporary", file, 64);
        EngineTestSupport.autocommit(db, "create table Owner (id bigint primary key, name varchar(20))");
        EngineTestSupport.autocommit(db, "insert into Owner (id, name) values (1, 'a')");
        List<String> before = files();
        Transaction tx = db.beginTransaction();
        EngineTestSupport.exec(db, tx, CREATE_HTE);
        EngineTestSupport.exec(db, tx, "insert into HTE_Sub(rn_, name) values (1, 'trace')");
        db.commit(tx);
        assertEquals(before, files());
        Transaction open = db.beginTransaction();
        EngineTestSupport.exec(db, open, "insert into HTE_Sub(rn_, name) values (1, 'trace')");
        EngineTestSupport.exec(db, open, "update Owner set name = 'b' where id in (select rn_ from HTE_Sub)");
        Path copy = Files.createDirectory(dir.resolve("copy"));
        for (Path each : list()) {
            Files.copy(each, copy.resolve(each.getFileName()));
        }
        db.rollback(open);
        EngineTestSupport.autocommit(db, "insert into Owner (id, name) values (2, 'b')");
        db.close();
        for (Path each : list()) {
            String text = new String(Files.readAllBytes(each), StandardCharsets.ISO_8859_1);
            assertFalse(text.contains("trace") || text.contains("HTE_Sub"), each.toString());
        }
        SeonDatabase crashed = new SeonDatabase("temporary-copy", copy.resolve("db"), 64);
        try {
            assertEquals(List.of("1:a"), EngineTestSupport.rows(crashed, "select id, name from Owner"));
            assertThrows(RuntimeException.class, () -> EngineTestSupport.rows(crashed, "select * from HTE_Sub"));
            EngineTestSupport.autocommit(crashed, CREATE_HTE);
        } finally {
            crashed.close();
        }
    }

    @Test
    @DisplayName("INSERT .. SELECT reads tables, other temporary tables and its own target as it was before")
    void insertSelect() throws SQLException {
        assertEquals(2, st.executeUpdate("insert into HT_Owner(id) select o.id from Owner o where o.name <> 'b'"));
        assertEquals("1,3", rows(conn, "select id from HT_Owner order by id"));
        assertEquals(2, st.executeUpdate("insert into HTE_Sub(rn_, id, name) select t.id, t.id * 10, o.name from HT_Owner t"
                + " join Owner o on o.id = t.id"));
        assertEquals("1:10:a,3:30:c", rows(conn, "select rn_, id, name from HTE_Sub order by rn_"));
        assertEquals(2, st.executeUpdate("insert into HTE_Sub(rn_, name) select rn_ + 1, name from HTE_Sub"));
        assertEquals("1:a,2:a,3:c,4:c", rows(conn, "select rn_, name from HTE_Sub order by rn_"));
        assertEquals("c", rows(conn, "select name from HTE_Sub where rn_ = 4"));
        assertEquals(0, st.executeUpdate("insert into HT_Owner select id from Owner where id > 100"));
        assertEquals(1, st.executeUpdate("insert into Owner(id, name) select rn_, name from HTE_Sub where rn_ > 3"));
        assertEquals("1:a,2:b,3:c,4:c", rows(conn, "select id, name from Owner order by id"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "42000|insert into HTE_Sub(rn_, name) select id from Owner",
            "42000|insert into HT_Owner select id, name from Owner where id > 100",
            "23505|insert into HTE_Sub(rn_, name) select id, name from Owner",
            "23505|insert into HTE_Sub(rn_, name) select id + 10, name from Owner union all select id + 11, name from Owner",
            "23502|insert into HTE_Sub(rn_, name) select case when id < 3 then id + 10 end, name from Owner",
            "23502|insert into HTE_Sub(name) select name from Owner",
            "22001|insert into HTE_Sub(rn_, name) select id + 10, case when id = 3 then 'too long' else name end from Owner",
    })
    @DisplayName("an INSERT .. SELECT that fails adds no row, and the rows of earlier statements stay")
    void failedInsertSelect(String state, String sql) throws SQLException {
        st.executeUpdate("insert into HTE_Sub(rn_, name) values (3, 'old')");
        assertState(state, sql);
        assertEquals("3:old", rows(conn, "select rn_, name from HTE_Sub"));
        assertEquals(3, st.executeUpdate("insert into HTE_Sub(rn_, name) select id + 10, name from Owner"));
    }

    @Test
    @DisplayName("INSERT .. SELECT sees no temporary row of another transaction")
    void insertSelectOfAnotherTransaction() throws SQLException {
        st.executeUpdate("insert into HT_Owner(id) select id from Owner");
        try (Statement second = other.createStatement()) {
            assertEquals(0, second.executeUpdate("insert into HTE_Sub(rn_) select id from HT_Owner"));
            assertEquals(1, second.executeUpdate("insert into HT_Owner(id) select id from Owner where id = 2"));
            assertEquals(1, second.executeUpdate("insert into HTE_Sub(rn_) select id from HT_Owner"));
        }
        assertEquals("1,2,3", rows(conn, "select id from HT_Owner order by id"));
        assertEquals("", rows(conn, "select rn_ from HTE_Sub"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1,3|exists (select 1 from Owner x join HT_Owner t on t.id = x.id where o._rowid_ = x._rowid_)",
            "1,3|exists (select 1 from HT_Owner t join Owner x on t.id = x.id where o._rowid_ = x._rowid_)",
            "1|exists (select 1 from Owner x where o._rowid_ = x._rowid_ and x.id in (select t.id from HT_Owner t where t.id < 3))",
            "2|not exists (select 1 from Owner x join HT_Owner t on t.id = x.id where o._rowid_ = x._rowid_)",
            "3|exists (select 1 from Owner x join HT_Owner t on t.id = x.id where o._rowid_ = x._rowid_) and o.id > 1",
    })
    @DisplayName("a condition on _rowid_ whose subquery reads a temporary table finds the right rows")
    void rowIdConditions(String expected, String condition) throws SQLException {
        st.executeUpdate("insert into HT_Owner(id) select id from Owner where id <> 2");
        int count = expected.split(",").length;
        assertEquals(count, st.executeUpdate("update Owner o set name = 'z' where " + condition));
        assertEquals(expected, rows(conn, "select id from Owner where name = 'z' order by id"));
        assertEquals(count, st.executeUpdate("delete from Owner o where " + condition));
        assertEquals("", rows(conn, "select id from Owner where name = 'z'"));
        assertEquals(String.valueOf(3 - count), rows(conn, "select count(*) from Owner"));
    }

    @Test
    @DisplayName("MERGE reads a temporary table but does not change one")
    void merge() throws SQLException {
        assertState("0A000", "merge into HT_Owner t using Owner s on t.id = s.id when not matched then insert (id) values (s.id)");
        st.executeUpdate("insert into HTE_Sub(rn_, name) values (1, 'x'), (4, 'y')");
        assertEquals(2, st.executeUpdate("merge into Owner t using HTE_Sub s on t.id = s.rn_"
                + " when matched then update set name = s.name when not matched then insert (id, name) values (s.rn_, s.name)"));
        assertEquals("1:x,2:b,3:c,4:y", rows(conn, "select id, name from Owner order by id"));
    }

    @Test
    @DisplayName("a database that reopens itself after a failure keeps the definitions, one that is closed and opened does not")
    void reopenedAfterFailure() throws SQLException {
        String file = TestDb.fileUrl(dir, "reopen") + ";mode=h2";
        try (Connection first = TestDb.connect(file); Statement own = first.createStatement()) {
            own.execute(CREATE_HT);
            own.execute("create table Owner (id bigint primary key, name varchar(20))");
            own.execute("insert into Owner (id, name) values (1, 'a'), (2, 'b')");
            first.setAutoCommit(false);
            own.executeUpdate("insert into HT_Owner(id) select id from Owner");
            SeonDatabase.crashHookForTest(point -> {
                if ("restore.begin".equals(point)) {
                    throw new IllegalStateException("injected restore failure");
                }
            });
            assertThrows(SQLException.class, () -> own.executeUpdate("insert into Owner (id) values (3), (1)"));
            assertTrue(first.unwrap(SeonConnection.class).getDatabase().isPoisoned());
        } finally {
            SeonDatabase.crashHookForTest(null);
        }
        try (Connection second = TestDb.connect(file); Statement own = second.createStatement()) {
            second.setAutoCommit(false);
            assertEquals("", rows(second, "select id from HT_Owner"));
            assertEquals(2, own.executeUpdate("insert into HT_Owner(id) select id from Owner"));
        }
        TestDb.closeDatabase(file);
        try (Connection third = TestDb.connect(file)) {
            assertEquals("42P01", assertThrows(SQLException.class, () -> rows(third, "select id from HT_Owner")).getSQLState());
            assertEquals("1:a,2:b", rows(third, "select id, name from Owner order by id"));
        } finally {
            TestDb.closeDatabase(file);
        }
    }

    @Test
    @DisplayName("definitions that are taken over leave a name to the table that has it")
    void takeOver() throws SQLException {
        try (SeonDatabase reopened = new SeonDatabase("temporary-reopened", null, 64)) {
            EngineTestSupport.autocommit(reopened, "create table ht_owner (id int)");
            reopened.tempTables.takeOver(conn.unwrap(SeonConnection.class).getDatabase().tempTables, reopened.getCatalog());
            assertNull(reopened.tempTables.find("HT_Owner"));
            assertNotNull(reopened.tempTables.find("HTE_Sub"));
        }
    }

    @Test
    @DisplayName("the name of a table that the same transaction dropped is not free, as a rollback brings the table back")
    void droppedInTheSameTransaction() throws SQLException {
        st.execute("drop table Owner");
        assertState("0A000", "create global temporary table Owner(id bigint)");
        conn.rollback();
        assertEquals(1, st.executeUpdate("insert into Owner(id, name) values (4, 'd')"));
        conn.commit();
        assertEquals("4", rows(other, "select count(*) from Owner"));
        st.execute("drop table Owner");
        conn.commit();
        st.execute("create global temporary table Owner(id bigint)");
    }

    private List<Path> list() throws IOException {
        try (Stream<Path> all = Files.list(dir)) {
            return all.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private List<String> files() throws IOException {
        List<String> all = new ArrayList<>();
        for (Path each : list()) {
            // the lock file belongs to the running process
            if (!each.toString().endsWith(".lock")) {
                all.add(each.getFileName() + ":" + Arrays.hashCode(Files.readAllBytes(each)));
            }
        }
        return all;
    }

    private void assertState(String state, String sql) {
        assertEquals(state, assertThrows(SQLException.class, () -> st.execute(sql), sql).getSQLState(), sql);
    }

    private static String rows(Connection from, String sql) throws SQLException {
        try (Statement own = from.createStatement(); ResultSet rs = own.executeQuery(sql)) {
            StringJoiner all = new StringJoiner(",");
            while (rs.next()) {
                StringJoiner row = new StringJoiner(":");
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.add(String.valueOf(rs.getObject(i)));
                }
                all.add(row.toString());
            }
            return all.toString();
        }
    }
}

package com.seon.seonsql.engine;

import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.ChildDatabase;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MergeTest extends BulkDmlTestSupport {
    private static final String UPSERT = "merge into emp as t using (select cast(? as int) id, cast(? as varchar) name) as s"
            + " on (t.id = s.id) when not matched then insert (id, name) values (s.id, s.name)"
            + " when matched then update set name = s.name";

    @ParameterizedTest
    @DisplayName("Hibernate가 보내는 모양을 실행한다")
    @CsvSource(delimiter = '|', quoteCharacter = '#', value = {
            "2 | merge into emp e1_0 using (values (1,'dup',9), (7,'new',9)) excluded(id,name,age) on (e1_0.id=excluded.id)"
                    + " when matched then update set name=excluded.name when not matched then insert (id,name,age)"
                    + " values (excluded.id,excluded.name,excluded.age) | 1,dup,31 2,b,32 3,c,33 4,d,34 7,new,9",
            "1 | merge into emp e1_0 using (values (1,'dup'), (7,'new')) excluded(id,name) on (e1_0.id=excluded.id)"
                    + " when not matched then insert (id,name) values (excluded.id,excluded.name) | 1,a,31 2,b,32 3,c,33 4,d,34 7,new,20",
            "2 | merge into emp as t using (select 0,e1_0._rowid_ from emp e1_0 join dept d1_0 on d1_0.id=e1_0.dept_id where"
                    + " d1_0.name='dev') s(c0,c1) on t._rowid_=s.c1 when matched then update set t.age=s.c0 | 1,a,0 2,b,0 3,c,33 4,d,34",
            "2 | merge into emp t using dept s on t.dept_id=s.id and t.id<>2 when matched and s.id=1 then delete"
                    + " when matched then update set name=s.name, age=default when not matched then insert values (9,'no',null,1)"
                    + " when not matched and 1=1 then insert (id) values (8) | 2,b,32 3,ops,20 4,d,34",
    })
    void runsWhatHibernateSends(int count, String sql, String expected) throws SQLException {
        assertEquals(count, st.executeUpdate(sql));

        assertEquals(expected, rows("select id, name, age from emp order by id"));
    }

    @ParameterizedTest
    @DisplayName("WHEN은 앞에서부터 처음 맞는 하나만 적용한다")
    @CsvSource(delimiter = '|', quoteCharacter = '#', value = {
            "1,null | 0 | 1,a",
            "1,5 | 1 | 1,upd",
            "1,9 | 1 | ##",
            "7,null | 0 | ##",
            "7,5 | 1 | 7,ins",
    })
    void takesTheFirstActionThatApplies(String source, int count, String expected) throws SQLException {
        assertEquals(count, st.executeUpdate("merge into emp t using (values (" + source + ")) s(id, v) on t.id = s.id"
                + " when not matched and s.v is not null then insert (id, name) values (s.id, 'ins')"
                + " when matched and s.v > 8 then delete when matched and s.v > 4 then update set name = 'upd'"
                + " when matched and s.v > 3 then delete"));

        assertEquals(expected, rows("select id, name from emp where id = " + source.charAt(0)));
    }

    @ParameterizedTest
    @DisplayName("한 행을 두 번 고치거나 이미 있는 키를 넣으면 아무것도 바뀌지 않는다")
    @CsvSource(delimiter = '|', quoteCharacter = '#', value = {
            "21000 | using (values (2), (1), (1)) s(id) on t.id = s.id when matched then update set age = 0",
            "21000 | using (values (1), (1)) s(id) on t.id = s.id when not matched then insert (id) values (5)",
            "23505 | using (values (1), (7), (7)) s(id) on t.id = s.id when matched then delete when not matched then insert (id) values (s.id)",
            "23502 | using (values (1), (2)) s(id) on t.id = s.id when matched and s.id = 1 then delete when matched then update set id = null",
            "42000 | using (values (1)) s(id) on t.id = s.id when not matched then insert (id, name) values (1)",
            "42703 | using (values (1)) s(id) on t.id = s.id when matched then update set nope = 1",
            "42000 | using emp t on t.id = t.id when matched then delete",
            "42000 | using (values (1)) s(id) on t.id = s.id",
            "42000 | using (values (1)) s(id) on t.id = s.id when matched then insert (id) values (1)",
            "42000 | using (values (1)) s(id) on t.id = s.id when not matched then delete",
    })
    void failsAsAWhole(String sqlState, String merge) throws SQLException {
        assertFails(sqlState, "merge into emp t " + merge);

        assertEquals("1,31 2,32 3,33 4,34", rows("select id, age from emp order by id"));
    }

    @Test
    @DisplayName("이 문장이 지운 행과 다시 만나는 원본 행은 맞는 행이 없는 것으로 본다")
    void insertsAfterItsOwnDelete() throws SQLException {
        assertEquals(2, st.executeUpdate("merge into emp t using (values (1, 'x'), (1, 'y')) s(id, name) on t.id = s.id"
                + " when matched then delete when not matched then insert (id, name) values (s.id, s.name)"));

        assertEquals("1,y,null,20", rows("select * from emp where id = 1"));
    }

    @Test
    @DisplayName("외래키 동작과 검사가 DELETE, UPDATE, INSERT와 같다")
    void appliesReferentialActions() throws SQLException {
        st.execute("create table badge (id int primary key, emp_id int, boss_id int,"
                + " foreign key (emp_id) references emp (id) on delete cascade on update cascade,"
                + " foreign key (boss_id) references badge (id))");
        st.execute("insert into badge values (1, 1, null), (2, 2, null), (3, 3, 2)");

        st.executeUpdate("merge into emp t using (values (1), (3)) s(id) on t.id = s.id when matched and s.id = 1 then delete"
                + " when matched then update set id = 30");
        assertEquals("2,2,null 3,30,2", rows("select * from badge order by id"));

        assertFails("23503", "merge into badge t using (values (2)) s(id) on t.id = s.id when matched then delete");
        assertFails("23503", "merge into badge t using (values (9)) s(id) on t.id = s.id when not matched then insert values (9, 99, null)");
        assertFails("23503", "merge into badge t using (values (9)) s(id) on t.id = s.id when not matched then insert values (9, 2, 98)");
        assertEquals(2, st.executeUpdate("merge into badge t using (values (8, 9), (9, 9)) s(id, boss) on t.id = s.id"
                + " when not matched then insert values (s.id, 2, s.boss)"));
        assertEquals("2,2,null 3,30,2 8,2,9 9,2,9", rows("select * from badge order by id"));
    }

    @Test
    @DisplayName("원본 행마다 대상 테이블을 읽지 않는다")
    void usesTheIndexOfTheTarget() throws SQLException {
        for (int size = 4; size < 4000; size *= 2) {
            st.executeUpdate("insert into emp (id, dept_id) select id + " + size + ", 2 from emp");
        }
        long scans = db.getFullScanCount();
        try (PreparedStatement ps = conn.prepareStatement(UPSERT)) {
            for (int id : new int[]{5, 3000, 9000}) {
                ps.setInt(1, id);
                ps.setString(2, "u" + id);
                assertEquals(1, ps.executeUpdate());
            }
        }

        assertEquals(scans, db.getFullScanCount());
        assertEquals("5,u5 3000,u3000 9000,u9000", rows("select id, name from emp where id in (5, 3000, 9000) order by id"));
    }

    @Test
    @DisplayName("EXPLAIN은 실행하지 않고 대상과 원본을 어떻게 읽는지 보여 준다")
    void explainsWithoutChanging() throws SQLException {
        for (String[] planned : new String[][]{
                {"merge into emp t using (values (1)) s(id) on t.id = s.id when matched then delete", "TABLE_MERGE"},
                {"delete from emp where _rowid_ = 5", "_rowid_"},
                {"insert into emp (id) select id + 10 from emp where id = 1", "__pk"}}) {
            String plan = QueryExplainer.explain(db, planned[0], true).toString();
            assertTrue(plan.contains(planned[1]), plan);
        }

        assertEquals("4", rows("select count(*) from emp"));
    }

    @Test
    @DisplayName("REPEATABLE READ에서 스냅샷 뒤에 바뀐 행을 만나면 40001이다")
    void refusesNewerRowsInRepeatableRead() throws SQLException {
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        conn.setAutoCommit(false);
        assertEquals("4", rows("select count(*) from emp"));
        try (Connection other = TestDb.connect(url); Statement change = other.createStatement()) {
            change.executeUpdate("update emp set age = 1 where id = 1");
        }

        assertFails("40001", "merge into emp t using (values (1)) s(id) on t.id = s.id when matched then update set age = 2");
        conn.rollback();
        assertEquals("1", rows("select age from emp where id = 1"));
    }

    @Test
    @DisplayName("버전 조건이 맞지 않으면 0행이고 배치와 생성 키도 동작한다")
    void worksThroughJdbc() throws SQLException {
        st.execute("create table item (id bigint generated by default as identity primary key, name varchar(20) unique, version int)");
        String sql = "merge into item t using (select cast(? as varchar) name, cast(? as int) version) s on t.name = s.name"
                + " when not matched then insert (name, version) values (s.name, s.version)"
                + " when matched and t.version <= ? then update set version = s.version + 1";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (Object[] row : new Object[][]{{"a", 1}, {"b", 1}, {"a", 1}, {"a", 1}}) {
                ps.setObject(1, row[0]);
                ps.setObject(2, row[1]);
                ps.setObject(3, row[1]);
                ps.addBatch();
            }
            assertArrayEquals(new int[]{1, 1, 1, 0}, ps.executeBatch());
            ps.setString(1, "c");
            ps.setInt(2, 1);
            ps.setInt(3, 1);
            assertEquals(1, ps.executeUpdate());
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertTrue(keys.next());
                assertEquals(3, keys.getLong(1));
                assertFalse(keys.next());
            }
        }
        assertEquals("1,a,2 2,b,1 3,c,1", rows("select * from item order by id"));
    }

    @Test
    @DisplayName("savepoint로 되돌리고, 실패한 문장 뒤에도 트랜잭션을 이어 간다")
    void rollsBackToASavepoint() throws SQLException {
        conn.setAutoCommit(false);
        st.executeUpdate("merge into emp t using (values (1), (7)) s(id) on t.id = s.id when matched then update set name = 'm'"
                + " when not matched then insert (id, name) values (s.id, 'n')");
        Savepoint savepoint = conn.setSavepoint();
        st.executeUpdate("merge into emp t using (values (1), (7), (8)) s(id) on t.id = s.id when matched then delete"
                + " when not matched then insert (id) values (s.id)");
        assertEquals("2 3 4 8", rows("select id from emp order by id"));
        assertFails("23505", "insert into emp (id) select id + 1 from emp order by id desc");
        conn.rollback(savepoint);
        assertFails("21000", "merge into emp t using (values (2), (2)) s(id) on t.id = s.id when matched then update set name = 'x'");
        conn.commit();

        assertEquals("1,m 2,b 3,c 4,d 7,n", rows("select id, name from emp order by id"));
    }

    @ParameterizedTest
    @DisplayName("같은 키를 동시에 MERGE하면 한쪽이 기다렸다가 H2와 같이 끝난다")
    @CsvSource(delimiter = '|', quoteCharacter = '#', value = {
            "merge into emp t using (values (7)) s(id) on t.id=s.id when not matched then insert (id,age) values (7,1) | true | 23505 | 7,1",
            "merge into emp t using (values (7)) s(id) on t.id=s.id when not matched then insert (id,age) values (7,1) | false | 1 | 7,2",
            "update emp set age = 40 where id = 1 | true | 1 | 1,42",
            "delete from emp where id = 1 | true | 1 | 1,2",
            "delete from emp where id = 1 | false | 1 | 1,33",
            "update emp set id = 70 where id = 1 | true | 1 | 1,2",
    })
    void waitsForTheSameKey(String first, boolean isCommitted, String outcome, String expected) throws Exception {
        String id = expected.substring(0, 1);
        String second = "merge into emp t using (values (" + id + ")) s(id) on t.id=s.id when matched then update set age=t.age+2"
                + " when not matched then insert (id,age) values (s.id,2)";
        try (Connection other = TestDb.connect(url); Statement change = other.createStatement()) {
            other.setAutoCommit(false);
            change.executeUpdate(first);
            CompletableFuture<String> waiting = CompletableFuture.supplyAsync(() -> {
                try {
                    return String.valueOf(st.executeUpdate(second));
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            });
            TimeUnit.MILLISECONDS.sleep(200);
            assertFalse(waiting.isDone());
            if (isCommitted) {
                other.commit();
            } else {
                other.rollback();
            }
            assertEquals(outcome, waiting.get(10, TimeUnit.SECONDS));
        }
        assertEquals(expected, rows("select id, age from emp where id = " + id));
    }

    @Test
    @DisplayName("여러 스레드가 같은 키들을 올려도 더한 값을 잃지 않는다")
    void losesNoUpdate() throws Exception {
        st.execute("create table hits (id int primary key, n int)");
        int threads = 6;
        int rounds = 150;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    int done = 0;
                    try (Connection own = TestDb.connect(url); PreparedStatement ps = own.prepareStatement("merge into hits t"
                            + " using (select cast(? as int) id) s on t.id = s.id when matched then update set n = t.n + 1"
                            + " when not matched then insert values (s.id, 1)")) {
                        for (int i = 0; i < rounds; i++) {
                            ps.setInt(1, i % 40);
                            try {
                                done += ps.executeUpdate();
                            } catch (SQLException e) {
                                assertEquals("23505", e.getSQLState());
                            }
                        }
                    }
                    return done;
                }));
            }
            int total = 0;
            for (Future<Integer> result : results) {
                total += result.get(60, TimeUnit.SECONDS);
            }
            assertEquals("40," + total, rows("select count(*), sum(n) from hits"));
            assertEquals("40", rows("select count(*) from hits h where n = (select n from hits i where i.id = h.id)"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("강제로 끝낸 뒤 다시 열어도 커밋한 INSERT SELECT, MERGE, _rowid_ DELETE가 그대로다")
    void survivesACrash(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("crash");
        ChildDatabase child = ChildDatabase.open(base,
                "create table a (id int primary key, v int)",
                "create table b (id int primary key, a_id int, foreign key (a_id) references a (id) on delete cascade)",
                "insert into a values (1, 1), (2, 2), (3, 3)",
                "insert into a select id + 10, v from a",
                "insert into b select id, id from a",
                "merge into a t using (values (1, 9), (2, 0), (50, 5)) s(id, v) on t.id = s.id when matched and s.v = 0 then delete"
                        + " when matched then update set v = s.v when not matched then insert values (s.id, s.v)",
                "delete from a t where exists (select 1 from a x join b y on y.a_id = x.id where x.v = 3 and t._rowid_ = x._rowid_)");
        try {
            assertEquals("OPENED", child.outcome());
        } finally {
            child.kill();
        }
        String fileUrl = "jdbc:seonsql:file:" + base;
        try (Connection reopened = TestDb.connect(fileUrl)) {
            assertEquals("1,9 11,1 12,2 50,5", rows(reopened, "select * from a order by id"));
            assertEquals("1,1 11,11 12,12", rows(reopened, "select * from b order by id"));
        } finally {
            TestDb.closeDatabase(fileUrl);
        }
    }

    @Test
    @DisplayName("원격 연결과 초기화 스크립트에서도 실행된다")
    void worksRemotelyAndInScripts(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("init.sql");
        Files.writeString(script, """
                create table t (id int primary key, v int);
                insert into t (id, v) select 1, 5 union all select 2, 6;
                merge into t x using (values (2, 7), (3, 8)) s(id, v) on x.id = s.id
                  when matched then update set v = s.v when not matched then insert values (s.id, s.v);
                """);
        String name = "merge_remote_" + System.nanoTime();
        String local = "jdbc:seonsql:mem:" + name;
        try (Connection owner = TestDb.connect(local + ";init=file:" + script + ";server=true;serverPort=0;serverPassword=secret-for-tests");
             Connection remote = DriverManager.getConnection("jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + name,
                     "test", "secret-for-tests");
             Statement statement = remote.createStatement()) {
            assertEquals("1,5 2,7 3,8", rows(owner, "select * from t order by id"));
            assertEquals(2, statement.executeUpdate("merge into t x using (values (1), (4)) s(id) on x.id = s.id"
                    + " when matched then delete when not matched then insert values (s.id, 9)"));
            assertEquals(3, statement.executeUpdate("insert into t select id + 10, v from t"));
            assertEquals(1, statement.executeUpdate("delete from t x where exists (select 1 from t y where y.v = 7 and y.id > 10"
                    + " and x._rowid_ = y._rowid_)"));
            statement.execute("create table g (id bigint generated by default as identity primary key, v int)");
            assertEquals(5, statement.executeUpdate("insert into g (v) select v from t", Statement.RETURN_GENERATED_KEYS));
            try (ResultSet keys = statement.getGeneratedKeys()) {
                assertTrue(keys.next());
                assertEquals(1, keys.getLong(1));
            }
            assertEquals("2,7 3,8 4,9 13,8 14,9", rows(remote, "select * from t order by id"));
        } finally {
            TestDb.closeDatabase(local);
        }
    }
}

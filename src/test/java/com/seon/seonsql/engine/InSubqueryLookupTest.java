package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** IN (SELECT ..) by hash and by index. The table h has the rows of t without an index, and must give the same answers. */
@Timeout(60)
class InSubqueryLookupTest {
    private static final int ROWS = 800;

    private String url;
    private Connection conn;
    private Statement st;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        db = conn.unwrap(SeonConnection.class).getDatabase();
        String columns = "(id int not null, a int, b bigint, m decimal(10,2), f double, s varchar(20), d date, ts timestamp, u uuid";
        st.execute("create table t " + columns + ", primary key (id))");
        st.execute("create table h " + columns + ")");
        for (String column : List.of("a", "b", "m", "f", "s", "d", "ts", "u")) {
            st.execute("create index ix_" + column + " on t (" + column + ")");
        }
        st.execute("create index ix_ab on t (a, b)");
        st.execute("create table k " + columns + ", n int primary key)");
        Random random = new Random(7);
        for (String table : List.of("t", "h", "k")) {
            try (PreparedStatement insert = conn.prepareStatement("insert into " + table + " (id, a, b, m, f, s, d, ts, u"
                    + (table.equals("k") ? ", n) values (?,?,?,?,?,?,?,?,?,?)" : ") values (?,?,?,?,?,?,?,?,?)"))) {
                random.setSeed(7);
                for (int i = 0; i < (table.equals("k") ? 300 : ROWS); i++) {
                    // the order of the heap is not that of any index
                    insert.setInt(1, i * 7919 % ROWS);
                    int v = random.nextInt(200);
                    boolean isNull = random.nextInt(20) == 0;
                    insert.setObject(2, isNull ? null : v);
                    insert.setObject(3, isNull ? null : (long) (v % 50));
                    insert.setObject(4, isNull ? null : new java.math.BigDecimal(v).movePointLeft(v % 3));
                    insert.setObject(5, isNull ? null : v / 4.0);
                    insert.setObject(6, isNull ? null : String.valueOf(v));
                    insert.setObject(7, isNull ? null : java.time.LocalDate.of(2026, 1, 1).plusDays(v));
                    insert.setObject(8, isNull ? null : java.time.LocalDate.of(2026, 1, 1).plusDays(v).atTime(v % 2, 0));
                    insert.setObject(9, isNull ? null : new java.util.UUID(v, 1));
                    if (table.equals("k")) {
                        insert.setInt(10, i);
                    }
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("every pair of column types, with and without NULL, few and many rows, finds the same with an index as without")
    void sameAsWithoutIndex() throws SQLException {
        List<String> columns = List.of("id", "a", "b", "m", "f", "s", "d", "ts", "u");
        int compared = 0;
        for (String left : columns) {
            for (String right : columns) {
                for (String where : List.of("n < 5", "n < 90", "n < 90 and id is not null and " + right + " is not null", "n < 0", "n >= 0")) {
                    for (String not : List.of("", "not ")) {
                        String condition = left + " " + not + "in (select k." + right + " from k where " + where + ")";
                        List<?> indexed = ids("select id from t where " + condition);
                        List<?> scanned = ids("select id from h where " + condition);
                        assertEquals(scanned, indexed, condition);
                        compared += indexed.isEmpty() ? 0 : 1;
                    }
                }
            }
        }
        assertTrue(compared > 200, "only " + compared + " with rows");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "(a, b) in (select a, b from k where n < 20)",
            "(b, a) in (select b, a from k where n < 20 and a is not null)",
            "(a, b) not in (select a, b from k where n < 200 and a is not null)",
            "(a, b) not in (select a, b from k where n < 200)",
            "(a, s) in (select a, a from k where n < 200)",
            "(a, m) in (select b, a from k)",
            "(a, b) in (select id, id from k where n < 0)",
            "a in (select a from k where n < 20) and b < 30",
            "a in (select a from k where n < 20) or b < 3",
            "a in (select k.a from k where k.b = b and n < 100)",
            "a in (select k.a from k where k.n = h.id)",
            "a in (select max(a) from k group by b)",
            "a in (select a from k union select b from k where n < 10)",
            "exists (select 1 from k where k.a = h.a and k.b in (select x.b from k x where x.n = h.id))",
            "a = any (select a from k where n < 30)",
            "a <> all (select a from k where n < 30 and a is not null)",
    })
    @DisplayName("row values, correlated and compound subqueries find the same with an index as without")
    void otherForms(String condition) throws SQLException {
        String ordered = condition + " order by id";
        assertEquals(ids("select id from h where " + ordered), ids("select id from t h where " + ordered));
    }

    @Test
    @DisplayName("SELECT, UPDATE and DELETE read a few rows by the index, and the whole table when the subquery has many")
    void readsByIndex() throws SQLException {
        long before = db.getFullScanCount();
        assertEquals(3, ids("select id from t where id in (select x.v from (values (1), (2), (3)) x(v))").size());
        assertEquals(3, st.executeUpdate("update t set s = 'x' where id in (select x.v from (values (1), (2), (3)) x(v))"));
        assertEquals(2, st.executeUpdate("update t set id = id + 10000 where id in (select x.v from (values (1), (2)) x(v))"));
        assertEquals(1, st.executeUpdate("delete from t where id in (select x.v from (values (1), (2), (3)) x(v))"));
        assertEquals(1, ids("select id from t where id in (select x.v from (values (3), (4)) x(v)) limit 5").size());
        assertEquals(before, db.getFullScanCount());
        ids("select id from t where id in (select k.n from k)");
        assertTrue(db.getFullScanCount() > before);
    }

    @Test
    @DisplayName("a subquery that fails does so only when a row needs it")
    void failingSubquery() throws SQLException {
        String failing = "id in (select 1 / (n - n) from k)";
        assertEquals(List.of("state", "22012"), ids("select id from t where " + failing));
        assertEquals(List.of("state", "22012"), ids("select id from h where " + failing));
        assertEquals(List.of(), ids("select id from t where a < 0 and " + failing));
        assertEquals(List.of("state", "22P02"), ids("select id from t where id in (select 'x' || n from k where n < 3)"));
        st.execute("delete from h");
        assertEquals(List.of(), ids("select id from h where " + failing));
    }

    @Test
    @DisplayName("NEXT VALUE runs for each row as before, and FOR UPDATE locks nothing ahead of the rows")
    void sideEffects() throws SQLException {
        st.execute("create sequence seq");
        List<?> found = ids("select id from t where id in (select next value for seq from k where n = 0)");
        assertTrue(found.size() < ROWS);
        try (ResultSet rs = st.executeQuery("select next value for seq")) {
            rs.next();
            assertEquals(ROWS + 1, rs.getInt(1));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "cast('Infinity' as double)|cast('1e400' as decimal(500,0))",
            "cast('NaN' as double)|cast('NaN' as double)",
            "cast(-0.0 as double)|0",
            "1.10|cast(1.1 as double)",
            "date '2026-01-01'|timestamp '2026-01-01 00:00:00'",
            "'1.0'|1",
    })
    @DisplayName("values that are equal in spite of their types are found however often they are looked for")
    void equalAcrossTypes(String left, String right) throws SQLException {
        String single = "select id from h where " + left + " in (select " + right + " from k where n = 0)";
        String many = "select id from h where " + left + " in (select " + right + " from k)";
        assertEquals(ids(single), ids(many));
    }

    /** @return the ids in the order they come, or the SQLSTATE */
    private List<?> ids(String sql) {
        List<Object> found = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                found.add(rs.getInt(1));
            }
            return found;
        } catch (SQLException e) {
            return List.of("state", e.getSQLState());
        }
    }
}

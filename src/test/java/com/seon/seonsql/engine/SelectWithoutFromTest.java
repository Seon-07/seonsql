package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A SELECT without FROM has one row, which its other clauses may drop. Expected results are those of H2. */
class SelectWithoutFromTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("create table t (id int primary key, v int)");
        st.execute("insert into t values (1, 10), (2, 20), (3, null)");
        st.execute("create sequence seq start with 1 increment by 1");
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
            "select 1 where 1 = 0 | none",
            "select 1 where null | none",
            "select 1 where 1 = 1 | 1",
            "select 1 having 1 = 0 | none",
            "select 1 having 1 = 1 | 1",
            "select 1 limit 0 | none",
            "select 1 limit 5 | 1",
            "select 1 offset 1 | none",
            "select 1 offset 0 rows fetch first 1 rows only | 1",
            "select 1 order by 1 fetch first 0 rows only | none",
            "select distinct 1 where 1 = 0 | none",
            "select distinct 1, 2 order by 2 | 1,2",
            "select 3 group by 1 | 3",
            "select 3 where 1 = 0 group by 1 | none",
            "select 1 where 1 = 0 for update | none",
            "select 1 where 1 = 1 for update | 1",
            "select count(*) | 1",
            "select count(*) where 1 = 0 | 0",
            "select max(3) where 1 = 0 | null",
            "select max(3), sum(2) + 1 | 3,3",
            "select count(*) where 1 = 0 having count(*) > 0 | none",
            "select row_number() over () | 1",
            "select row_number() over () where 1 = 0 | none",
            "select row_number() over () limit 0 | none",
            "select 1 union all select 2 where 1 = 0 | 1",
            "select 1 where 1 = 0 union select 2 | 2",
            "select 1 intersect select 1 where 1 = 0 | none",
            "select 1 except select 1 where 1 = 0 | 1",
            "select * from (select 1 a where 1 = 0) x | none",
            "select * from (select 1 a, 2 b where 1 = 1) x where a = 1 | 1,2",
            "select * from (select 1 a, 2 b where 1 = 1) x where a = 2 | none",
            "select t.id, x.a from t left join (select 1 a where 1 = 0) x on x.a = t.id order by t.id | 1,null;2,null;3,null",
    })
    @DisplayName("WHERE, HAVING, LIMIT and OFFSET count without FROM")
    void clausesWithoutFrom(String sql, String expected) throws SQLException {
        assertEquals(expected == null ? "" : expected, rows(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
            "select id from t where exists (select 1 where 1 = 0) | none",
            "select id from t where not exists (select 1 where 1 = 0) order by id | 1;2;3",
            "select id from t where exists (select 1 where t.id = 2) | 2",
            "select id from t where not exists (select 1 where t.id = 2) order by id | 1;3",
            "select id from t where exists (select 1 where v = 10) | 1",
            "select id from t where exists (select 1 limit 0) | none",
            "select id from t where exists (select count(*) where t.id = 2) order by id | 1;2;3",
            "select id from t where id in (select 1 where t.v = 99) | none",
            "select id from t where id in (select 1 where t.v = 10) | 1",
            "select id from t where id not in (select 1 where t.v = 99) order by id | 1;2;3",
            "select id from t where id in (select 2 where 1 = 0) | none",
            "select id from t where id = any (select 2 where 1 = 0) | none",
            "select id from t where id > all (select 2 where 1 = 0) order by id | 1;2;3",
            "select id, (select 5 where t.id = 1) from t order by id | 1,5;2,null;3,null",
            "select id, (select v where t.id = 1) c from t order by id | 1,10;2,null;3,null",
            "select id, (select count(*) where t.id = 1) from t order by id | 1,1;2,0;3,0",
            "select id from t where id = (select 2 where 1 = 0) | none",
            "select id from t where exists (select 1 where exists (select 1 where t.id = 3)) | 3",
            "select id from t where exists (select 1 where t._rowid_ is not null and t.id = 3) | 3",
            "select id from t where exists (select 1 where id = 1 union all select 1 where id = 3) order by id | 1;3",
    })
    @DisplayName("A subquery without FROM applies its condition to each outer row")
    void subqueriesWithoutFrom(String sql, String expected) throws SQLException {
        assertEquals(expected == null ? "" : expected, rows(sql));
    }

    @Test
    @DisplayName("INSERT .. SELECT without FROM stores nothing when WHERE does not hold")
    void insertUnlessPresent() throws SQLException {
        assertEquals(0, st.executeUpdate("insert into t select 9, 9 where 1 = 0"));
        assertEquals(0, st.executeUpdate("insert into t select 9, 9 where not exists (select 1 from t where id = 1)"));
        try (PreparedStatement ps = conn.prepareStatement("insert into t (id, v) select ?, ? where not exists (select 1 from t where id = ?)")) {
            for (int id : new int[]{1, 9, 9}) {
                ps.setInt(1, id);
                ps.setInt(2, 90);
                ps.setInt(3, id);
                ps.executeUpdate();
            }
        }
        assertEquals("1,10;2,20;3,null;9,90", rows("select id, v from t order by id"));

        st.execute("create global temporary table g (id int not null, primary key (id)) transactional");
        conn.setAutoCommit(false);
        assertEquals(0, st.executeUpdate("insert into g select 1 where 1 = 0"));
        assertEquals(1, st.executeUpdate("insert into g select 1 where not exists (select 1 from g)"));
        assertEquals(0, st.executeUpdate("insert into g select 2 where not exists (select 1 from g)"));
        assertEquals("1", rows("select id from g"));
        conn.rollback();
        conn.setAutoCommit(true);
    }

    @Test
    @DisplayName("UPDATE, DELETE and MERGE change only the rows their subquery holds for")
    void changesOnlyMatches() throws SQLException {
        assertEquals(0, st.executeUpdate("update t set v = 0 where exists (select 1 where 1 = 0)"));
        assertEquals(1, st.executeUpdate("update t set v = 21 where exists (select 1 where t.id = 2)"));
        assertEquals(3, st.executeUpdate("update t set v = (select 7 where t.id = 3)"));
        assertEquals("1,null;2,null;3,7", rows("select id, v from t order by id"));
        assertEquals(0, st.executeUpdate("merge into t using (select 1 a where 1 = 0) s on t.id = s.a when matched then delete"));
        assertEquals(0, st.executeUpdate("""
                merge into t using (select 8 a where 1 = 0) s on t.id = s.a when not matched then insert (id, v) values (s.a, 1)"""));
        assertEquals(0, st.executeUpdate("delete from t where exists (select 1 where 1 = 0)"));
        assertEquals(1, st.executeUpdate("delete from t where exists (select 1 where t.id = 2)"));
        assertEquals("1;3", rows("select id from t order by id"));
    }

    @Test
    @DisplayName("_rowid_ with EXISTS that has no FROM")
    void rowIdWithExists() throws SQLException {
        assertEquals(0, st.executeUpdate("delete from t where _rowid_ >= 0 and exists (select 1 where 1 = 0)"));
        assertEquals(1, st.executeUpdate("update t set v = 5 where _rowid_ >= 0 and exists (select 1 where t.id = 1)"));
        assertEquals(1, st.executeUpdate("delete from t where _rowid_ >= 0 and exists (select 1 where t._rowid_ = _rowid_ and id = 2)"));
        assertEquals(2, st.executeUpdate("delete from t where _rowid_ >= 0 and exists (select 1 where 1 = 1)"));
    }

    @Test
    @DisplayName("Parameters in WHERE, LIMIT and OFFSET are read again on each run")
    void parameters() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("select ? + 1 a where ? = 1 limit ? offset ?")) {
            int[][] runs = {{1, 1, 0, 1}, {2, 1, 0, 0}, {1, 0, 0, 0}, {1, 1, 1, 0}, {1, 1, 0, 1}};
            for (int[] run : runs) {
                ps.setInt(1, 41);
                ps.setInt(2, run[0]);
                ps.setInt(3, run[1]);
                ps.setInt(4, run[2]);
                try (ResultSet rs = ps.executeQuery()) {
                    assertEquals("a", rs.getMetaData().getColumnLabel(1).toLowerCase());
                    assertEquals(run[3] == 1, rs.next());
                    if (run[3] == 1) {
                        assertEquals(42, rs.getInt(1));
                        assertFalse(rs.next());
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("A row that WHERE drops takes no number from a sequence")
    void sequence() throws SQLException {
        assertEquals("", rows("select next value for seq where 1 = 0"));
        assertEquals("", rows("select next value for seq where exists (select 1 where 1 = 0)"));
        assertEquals("1", rows("select next value for seq"));
        assertEquals("2", rows("select next value for seq where 1 = 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select *", "select * where 1 = 1", "select * where 1 = 0", "select t.* where 1 = 0", "select * limit 0",
            "select *, row_number() over () where 1 = 0", "select * from (select * where 1 = 0) x",
            "select nosuch where 1 = 0", "select 1 where nosuch = 1", "select id from t where exists (select * where 1 = 1)",
            "select 1 order by 2", "select id from t where exists (select 1 where nosuch = 1)",
    })
    @DisplayName("There are no columns to read without FROM")
    void noColumns(String sql) {
        SQLException e = assertThrows(SQLException.class, () -> rows(sql));
        assertTrue(e.getSQLState().startsWith("42") || e.getSQLState().equals("0A000"), e.getSQLState() + " " + e.getMessage());
    }

    @Test
    @DisplayName("EXPLAIN works for a SELECT without FROM, on its own and as a subquery")
    void explain() throws SQLException {
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        for (String sql : new String[]{"select 1 where 1 = 0", "select count(*) where 1 = 0", "select 1 limit 0",
                "select row_number() over () where 1 = 0"}) {
            assertEquals("EXPRESSION_ONLY", QueryExplainer.explain(db, sql, true).get("accessType"), sql);
        }
        for (String sql : new String[]{"select id from t where id = (select 1 where 1 = 0)", "select id from t where id in (select 1 where 1 = 0)",
                "select * from (select 1 a where 1 = 0) x where a = 1", "select 1 union all select 2 where 1 = 0",
                "delete from t where _rowid_ >= 0 and exists (select 1 where 1 = 0)"}) {
            assertFalse(QueryExplainer.explain(db, sql, false).containsKey("error"), sql);
        }
    }

    private String rows(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.add(rs.getString(i));
                }
                rows.add(String.join(",", row.stream().map(String::valueOf).toList()));
            }
            return String.join(";", rows);
        }
    }
}

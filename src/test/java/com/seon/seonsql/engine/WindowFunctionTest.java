package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Window functions; the expected values are those of H2 2.3.232. */
class WindowFunctionTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("create table t (id int primary key, g varchar(5), a int, m decimal(10,2))");
        st.execute("create table empty_t (id int primary key, a int)");
        st.execute("""
                insert into t (id, g, a, m) values (1, 'x', 3, 1.50), (2, 'x', 3, 2.25), (3, 'y', null, null),
                (4, 'y', 1, 4.00), (5, null, 7, 5.10), (6, 'x', 5, 0.10)""");
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @ParameterizedTest
    @DisplayName("순위 함수와 앞뒤 행 함수의 값")
    @CsvSource(delimiter = '|', value = {
            "row_number() over(order by id desc)|6,5,4,3,2,1",
            "row_number() over(partition by g order by id)|1,2,1,2,1,3",
            "rank() over(order by a)|3,3,1,2,6,5",
            "rank() over(order by a desc)|3,3,6,5,1,2",
            "rank() over(order by a nulls last)|2,2,6,1,5,4",
            "dense_rank() over(order by a)|3,3,1,2,5,4",
            "percent_rank() over(order by a)|0.4,0.4,0.0,0.2,1.0,0.8",
            "cume_dist() over(partition by g order by a)|0.6666666666666666,0.6666666666666666,0.5,1.0,1.0,1.0",
            "ntile(4) over(order by id)|1,1,2,2,3,4",
            "ntile(100) over(order by id)|1,2,3,4,5,6",
            "lag(a) over(order by id)|null,3,3,null,1,7",
            "lag(a, 2, -1) over(partition by g order by id)|-1,-1,-1,-1,-1,3",
            "lead(m, 1, 0) over(order by id)|2.25,null,4.00,5.10,0.10,0",
            "lag(a, 0) over(order by id)|3,3,null,1,7,5",
            "lag(a, 1, 7.6) over(order by id)|8,3,3,null,1,7",
            "first_value(a) over(partition by g order by id)|3,3,null,null,7,3",
            "last_value(id) over(order by a)|2,2,3,4,5,6",
            "nth_value(id, 2) over(order by id)|null,2,2,2,2,2"
    })
    void rankingFunctions(String function, String expected) throws SQLException {
        assertEquals(expected, column(function));
    }

    @ParameterizedTest
    @DisplayName("집계 함수와 frame 의 값")
    @CsvSource(delimiter = '|', value = {
            "sum(a) over()|19,19,19,19,19,19",
            "sum(a) over(partition by g)|11,11,1,1,7,11",
            "sum(a) over(order by id)|3,6,6,7,14,19",
            "sum(a) over(order by a)|7,7,null,1,19,12",
            "sum(m) over(order by id)|1.50,3.75,3.75,7.75,12.85,12.95",
            "avg(a) over(partition by g order by id)|3.0,3.0,null,1.0,7.0,3.6666666667",
            "min(m) over(order by id)|1.50,1.50,1.50,1.50,1.50,0.10",
            "max(g) over(order by id)|x,x,y,y,y,y",
            "count(*) over(partition by g order by id)|1,2,1,2,1,3",
            "count(a) over(order by id)|1,2,2,3,4,5",
            "count(distinct a) over(order by id)|1,1,1,2,3,4",
            "stddev_pop(a) over(partition by g)|0.9428090415820634,0.9428090415820634,0.0,0.0,0.0,0.9428090415820634",
            "sum(a) filter (where id > 2) over(order by id)|null,null,null,1,8,13",
            "count(*) filter (where a > 1) over()|4,4,4,4,4,4",
            "listagg(g, '-') over(order by id)|x,x-x,x-x-y,x-x-y-y,x-x-y-y,x-x-y-y-x",
            "listagg(a, '-') within group (order by id desc) over(partition by g)|5-3-3,5-3-3,1,1,7,5-3-3",
            "sum(a) over(order by id rows unbounded preceding)|3,6,6,7,14,19",
            "sum(a) over(rows unbounded preceding)|3,6,6,7,14,19",
            "sum(a) over(order by a range unbounded preceding)|7,7,null,1,19,12",
            "sum(a) over(order by a range between current row and unbounded following)|18,18,19,19,7,12",
            "sum(a) over(order by id range between unbounded preceding and unbounded following)|19,19,19,19,19,19",
            "sum(a) over(order by id rows between 1 preceding and 1 following)|6,6,4,8,13,12",
            "sum(a) over(order by id rows between 1 following and 2 following)|3,1,8,12,5,null",
            "count(*) over(order by id rows between 1 following and 2 following)|2,2,2,2,1,0",
            "sum(a) over(order by id rows between 1 preceding and 2 preceding)|null,null,null,null,null,null",
            "sum(a) over(order by id rows between current row and unbounded following)|19,16,13,13,12,5",
            "max(a) over(order by id rows between 1 following and unbounded following)|7,7,7,7,5,null",
            "sum(a) over(order by id rows between id preceding and current row)|3,6,6,7,14,19",
            "first_value(id) over(order by id rows between 1 preceding and 1 preceding)|null,1,2,3,4,5"
    })
    void aggregatesOverFrames(String function, String expected) throws SQLException {
        assertEquals(expected, column(function));
    }

    @ParameterizedTest
    @DisplayName("윈도 함수는 GROUP BY 와 HAVING 뒤, DISTINCT 와 ORDER BY 와 LIMIT 앞에서 계산")
    @CsvSource(delimiter = '|', value = {
            "select g, count(*), sum(count(*)) over(order by g), rank() over(order by sum(a) desc) from t group by g order by g"
                    + "|null:1:1:2 x:3:4:1 y:2:6:3",
            "select g, row_number() over(order by g) from t group by g having count(*) > 1 order by 1 desc|y:2 x:1",
            "select row_number() over(order by g), g from t group by 2 order by 1|1:null 2:x 3:y",
            "select count(*), row_number() over() from t|6:1",
            "select count(*), sum(count(*)) over(), row_number() over() from empty_t|0:0:1",
            "select row_number() over() from empty_t|''",
            "select distinct sum(a) over(partition by g) from t order by 1|1 7 11",
            "select id, sum(a) over() s from t order by id fetch first 2 rows only|1:19 2:19",
            "select id, row_number() over(order by id desc) rn from t order by rn offset 1 rows fetch first 2 rows only|5:2 4:3",
            "select id from t order by row_number() over(order by a desc, id)|5 6 1 2 4 3",
            "select id, case when row_number() over(order by id) > 1 then 10 / (id - 1) end from t where id < 4 order by id|1:null 2:10 3:5",
            "select t.*, count(*) over() from t where id = 4|4:y:1:4.00:1",
            "select x.id, x.rn from (select id, row_number() over(partition by g order by id desc) from t) x(id, rn) where x.rn = 1 order by x.id"
                    + "|4:1 5:1 6:1",
            "select x.id, x.rn from (select id, g, row_number() over(order by id) rn from t) x where x.g = 'y' order by x.id|3:3 4:4",
            "select t.id, (select sum(u.a) over(order by u.id) from t u where u.id = t.id + 1) from t where t.id > 4|5:5 6:null",
            "select id from t where exists (select row_number() over() from t u where u.id = t.id + 4)|1 2",
            "select id from t where exists (select row_number() over() from t u where u.id = t.id offset 1 rows)|''",
            "select row_number() over(), sum(2) over()|1:2"
    })
    void orderOfEvaluation(String sql, String expected) throws SQLException {
        assertEquals(expected, query(sql));
    }

    @ParameterizedTest
    @DisplayName("허용하지 않는 자리와 잘못된 인수는 분명한 오류")
    @CsvSource(delimiter = '|', value = {
            "select id from t where row_number() over() = 1|0A000",
            "select id from t group by id, row_number() over()|0A000",
            "select g from t group by g having rank() over(order by g) = 1|0A000",
            "select t.id from t join t u on row_number() over() = u.id|0A000",
            "select a from t union select id from t order by row_number() over()|0A000",
            "select id from t limit row_number() over()|0A000",
            "update t set a = row_number() over()|0A000",
            "delete from t where row_number() over() = 1|0A000",
            "insert into empty_t values (1, row_number() over())|0A000",
            "create table c (id int primary key, a int, check (row_number() over() > 0))|0A000",
            "select sum(row_number() over()) from t|42803",
            "select rank() over(order by row_number() over()) from t|42803",
            "select row_number() over() from t group by 1|42803",
            "select row_number() over() from t group by 2|42000",
            "select upper(g) over() from t|42000",
            "select row_number(1) over() from t|42000",
            "select rank(*) over() from t|42000",
            "select sum(a) over(order by id rows between current row and 1 preceding) from t|42000",
            "select sum(a) over(order by id rows unbounded following) from t|42000",
            "select sum(a) over(order by id groups 1 preceding) from t|0A000",
            "select sum(a) over(order by id range 1 preceding) from t|0A000",
            "select sum(a) over(order by id rows 1 preceding exclude current row) from t|0A000",
            "select ntile(0) over(order by id) from t|HY024",
            "select nth_value(a, 0) over(order by id) from t|HY024",
            "select lag(a, -1) over(order by id) from t|HY024",
            "select lag(a, null) over(order by id) from t|HY024",
            "select sum(a) over(order by id rows between -1 preceding and current row) from t|HY024",
            "select id, row_number() over() from t for update skip locked|0A000"
    })
    void rejected(String sql, String sqlState) {
        assertEquals(sqlState, assertThrows(SQLException.class, () -> st.execute(sql)).getSQLState());
    }

    @Test
    @DisplayName("OVER, PARTITION, ROWS, RANGE 는 계속 컬럼 이름과 별칭으로 쓸 수 있음")
    void windowWordsAreNoKeywords() throws SQLException {
        st.execute("create table w (id int primary key, over int, partition int, rows int, range int, rank int)");
        st.execute("insert into w (id, over, partition, rows, range, rank) values (1, 2, 3, 4, 5, 6), (2, 1, 3, 3, 5, 6)");

        assertEquals("2:3:4:5:6", query("select over, partition, rows, range, rank from w where id = 1"));
        assertEquals("2", query("select count(*) over from w"));
        assertEquals("4", query("select over.rows from w over where over.id = 1"));
        assertEquals("1:7 2:3", query("select id, sum(rows) over(partition by partition, range order by over, rows rows unbounded preceding)"
                + " from w order by id"));
    }

    @Test
    @DisplayName("결과 컬럼의 이름과 타입")
    void resultColumns() throws SQLException {
        try (ResultSet rs = st.executeQuery("""
                select id, row_number() over() rn, cume_dist() over(order by id), lag(m) over(order by id), lag(g) over(order by id),
                count(*) over() from t""")) {
            ResultSetMetaData columns = rs.getMetaData();
            assertEquals("id,rn", columns.getColumnLabel(1) + "," + columns.getColumnLabel(2));
            assertEquals(List.of(Types.INTEGER, Types.BIGINT, Types.DOUBLE, Types.DECIMAL, Types.VARCHAR, Types.BIGINT),
                    List.of(columns.getColumnType(1), columns.getColumnType(2), columns.getColumnType(3), columns.getColumnType(4),
                            columns.getColumnType(5), columns.getColumnType(6)));
            assertEquals("t", columns.getTableName(1));
        }
    }

    @Test
    @DisplayName("파라미터를 인수, 정렬 키, frame, 바깥 조건에 사용")
    void parameters() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                select x.id, x.s from (select id, lag(id, ?, ?) over(order by mod(id, ?), id)
                + sum(id) over(order by id rows ? preceding) as s from t) x where x.s > ? order by x.id""")) {
            int[] values = {1, 100, 2, 1, 9};
            for (int i = 0; i < values.length; i++) {
                ps.setInt(i + 1, values[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertEquals("2:103 5:12 6:15", rowsOf(rs));
            }
        }
    }

    @Test
    @DisplayName("FOR UPDATE 는 읽은 행을 모두 잠금")
    void forUpdateLocksEveryRow() throws SQLException {
        conn.setAutoCommit(false);
        assertEquals("1:1", query("select id, row_number() over(order by id) from t order by id fetch first 1 rows only for update"));

        try (Connection other = TestDb.connect(url); Statement locking = other.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> locking.execute("select id from t where id = 6 for update nowait"));
            assertEquals("55P03", e.getSQLState());
        }
        conn.rollback();
    }

    @Test
    @DisplayName("메모리 한도를 넘으면 53200, 시간 제한을 넘으면 57014")
    void limits() throws SQLException {
        st.execute("create table big (id int primary key)");
        for (int start = 0; start < 40_000; start += 10_000) {
            st.execute("insert into big (id) values " + IntStream.range(start, start + 10_000).mapToObj(i -> "(" + i + ")")
                    .collect(Collectors.joining(",")));
        }
        assertEquals("40000", query("select max(rn) from (select row_number() over(order by id desc) rn from big) x"));

        System.setProperty("seonsql.maxJoinMb", "1");
        try {
            SQLException e = assertThrows(SQLException.class, () -> st.execute("select row_number() over(order by id desc) from big"));
            assertEquals("53200", e.getSQLState());
        } finally {
            System.clearProperty("seonsql.maxJoinMb");
        }

        st.setQueryTimeout(1);
        SQLException e = assertThrows(SQLException.class,
                () -> st.execute("select sum(id) over(order by id rows between 20000 preceding and 20000 following) from big"));
        assertEquals("57014", e.getSQLState());
    }

    @Test
    @DisplayName("실행 계획에 윈도 함수 단계와 안쪽 읽기 단계가 나옴")
    void explain() throws SQLException {
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        String plan = QueryExplainer.explain(db, "select id, rank() over(order by a), sum(a) over() from t where id = 1 order by id", false)
                .toString();
        assertTrue(plan.contains("INDEX_SCAN") && plan.contains("Window Functions (2)") && plan.contains("In-Memory Sort"), plan);
    }

    /** @return the value of function for each row of t, by id */
    private String column(String function) throws SQLException {
        try (ResultSet rs = st.executeQuery("select id, " + function + " from t order by id")) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(2));
            }
            return String.join(",", values.stream().map(String::valueOf).toList());
        }
    }

    private String query(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rowsOf(rs);
        }
    }

    private static String rowsOf(ResultSet rs) throws SQLException {
        StringJoiner rows = new StringJoiner(" ");
        while (rs.next()) {
            StringJoiner row = new StringJoiner(":");
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                row.add(String.valueOf(rs.getString(i)));
            }
            rows.add(row.toString());
        }
        return rows.toString();
    }
}

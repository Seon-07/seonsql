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
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Derived tables and set operations, as Hibernate writes them for H2. */
class DerivedTableTest {
    private static final String SHAPES = "(select r, id, name, null as w, 1 as clazz_ from Circle"
            + " union all select null as r, id, name, w, 2 as clazz_ from Square)";

    private String url;
    private Connection conn;
    private Statement st;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        conn = TestDb.connect(url);
        st = conn.createStatement();
        db = conn.unwrap(SeonConnection.class).getDatabase();
        st.execute("create table Dept (id bigint primary key, name varchar(20))");
        st.execute("create table emp (id bigint primary key, name varchar(20), dept_id bigint, salary decimal(10,2))");
        st.execute("create table Circle (id bigint primary key, name varchar(20), r int)");
        st.execute("create table Square (id bigint primary key, name varchar(20), w int)");
        st.execute("create table Owner (id bigint primary key, shape_id bigint)");
        st.execute("insert into Dept (id, name) values (1, 'dev'), (2, 'ops'), (9, 'empty')");
        st.execute("""
                insert into emp (id, name, dept_id, salary) values
                (1, 'ann', 1, 10.00), (2, 'bob', 1, 20.00), (3, 'ann', 2, 30.00), (4, 'eve', null, null)""");
        st.execute("insert into Circle (id, name, r) values (1, 'c1', 10), (3, 'c3', 30)");
        st.execute("insert into Square (id, name, w) values (2, 's2', 20), (4, 's4', 40)");
        st.execute("insert into Owner (id, shape_id) values (1, 3), (2, 4), (3, null), (4, 77)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "union|1,2,3",
            "union all|1,1,2",
            "intersect|1,2",
            "except|3,4",
            "union distinct|1,2,3",
    })
    @DisplayName("set operations combine two queries, and ORDER BY and FETCH belong to the result")
    void setOperations(String operator, String expected) throws SQLException {
        assertEquals(expected, String.join(",", rows("select e1_0.id from emp e1_0 " + operator
                + " select d1_0.id from Dept d1_0 order by 1 fetch first 3 rows only")));
    }

    @Test
    @DisplayName("INTERSECT binds tighter, the others run from left to right, parentheses decide otherwise")
    void precedence() throws SQLException {
        assertEquals(List.of("1", "2"), rows("select 1 union select 2 intersect select 2 order by 1"));
        assertEquals(List.of("2"), rows("(select 1 union select 2) intersect select 2 order by 1"));
        assertEquals(List.of("3"), rows("select 1 union select 3 except select 1 except select 2"));
        assertEquals(List.of("1", "3"), rows("(select 1 union select 3) except (select 1 except select 1) order by 1"));
        assertEquals(List.of("1", "1", "1"), rows("select 1 union select 1 union all select 1 union all select 1"));
        assertEquals(List.of("1"), rows("select 1 union all select 1 union select 1"));
        assertEquals(List.of("9"), rows("((select id from Dept order by id desc limit 1))"));
        assertEquals(List.of("2", "9"), rows("(select id from Dept order by id desc limit 2) order by 1"));
        assertEquals(List.of("3"), rows("select ((select 1) + 2)"));
        assertEquals(List.of("1", "2"), rows("select id from Dept where id in ((select dept_id from emp)) order by id"));
        assertEquals(List.of("1", "9"), rows("select id from Dept where id in ((select 1), 9) order by id"));
        assertEquals(List.of("5"), rows("select ((select 2 union select 2)) + 3"));
    }

    @Test
    @DisplayName("a part in parentheses has its own ORDER BY, and paging takes parameters")
    void partInParentheses() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("select s1_0.name from Square s1_0 union (select c1_0.name from Circle c1_0"
                + " order by 1) offset ? rows fetch first ? rows only")) {
            ps.setInt(1, 1);
            ps.setInt(2, 2);
            assertEquals(List.of("s4", "c1"), rows(ps));
        }
    }

    @Test
    @DisplayName("a FULL JOIN written as LEFT JOIN UNION ALL RIGHT JOIN keeps two columns of one name apart")
    void fullJoin() throws SQLException {
        assertEquals(List.of("1:1", "2:1", "3:2", "4:null", "null:9"), rows("""
                select e1_0.id,d1_0.id from emp e1_0 left join Dept d1_0 on d1_0.id=e1_0.dept_id
                union all select e1_0.id,d1_0.id from emp e1_0 right join Dept d1_0 on d1_0.id=e1_0.dept_id where e1_0.id is null"""));
        assertEquals(List.of("null:9", "4:null", "3:2"), rows("""
                select e1_0.id,d1_0.id from emp e1_0 left join Dept d1_0 on d1_0.id=e1_0.dept_id
                union all select e1_0.id,d1_0.id from emp e1_0 right join Dept d1_0 on d1_0.id=e1_0.dept_id where e1_0.id is null
                order by 1 desc nulls first fetch first 3 rows only"""));
    }

    @Test
    @DisplayName("a derived table is filtered, joined and grouped like a table")
    void derivedTables() throws SQLException {
        assertEquals(List.of("ann:2"), rows("select x1_0.n,x1_0.c from (select e1_0.name,count(e1_0.id) from emp e1_0"
                + " group by e1_0.name) x1_0(n,c) where x1_0.c>1"));
        assertEquals(List.of("dev:2", "ops:1"), rows("select d1_0.name,x1_0.c from Dept d1_0 join (select e1_0.dept_id,count(e1_0.id)"
                + " from emp e1_0 group by e1_0.dept_id) x1_0(did,c) on x1_0.did=d1_0.id order by d1_0.id"));
        assertEquals(List.of("1:ann", "1:ann", "2:ann", "2:ann", "9:null"), rows("""
                select d1_0.id,l1_0.nm from Dept d1_0 left join (select e1_0.name from emp e1_0) l1_0(nm) on true
                and l1_0.nm is not distinct from (select e1_0.name from emp e1_0 where e1_0.dept_id=d1_0.id
                order by e1_0.id fetch first 1 rows only) order by 1"""));
        assertEquals(List.of("1:2", "2:1"), rows("""
                select a.did, b.c from (select distinct dept_id from emp) a(did)
                join (select dept_id, count(*) from emp group by dept_id) b(did, c) on a.did = b.did order by a.did"""));
        assertEquals(List.of("3"), rows("select count(*) from (select y.id from (select id, dept_id from emp) y where y.dept_id is not null) x"));
        assertEquals(List.of("10.00:60.00"), rows("select min(x.s), sum(x.s) from (select salary from emp) x(s)"));
        assertEquals(List.of(), rows("select x.id from (select id from emp where id > 100 union select id from Dept where id > 100) x"));
        assertEquals(List.of("0"), rows("select count(x.id) from (select id from emp where id > 100) x"));
        assertEquals(List.of("1", "2", "3", "4"), rows("select id from (select id from emp)"));
    }

    @Test
    @DisplayName("RIGHT JOIN and LEFT JOIN fill in NULL for a derived table, whatever WHERE says about it")
    void outerJoins() throws SQLException {
        assertEquals(List.of("9:null"), rows("select d.id, x.did from Dept d left join (select dept_id from emp) x(did)"
                + " on x.did = d.id where x.did is null"));
        assertEquals(List.of("null:9"), rows("select x.did, d.id from (select dept_id from emp) x(did) right join Dept d"
                + " on x.did = d.id where x.did is null"));
        assertEquals(List.of("1:3", "2:4"), rows("select o.id, s.id from Owner o left join " + SHAPES
                + " s on s.id=o.shape_id where s.id > 2 order by o.id"));
        assertEquals(List.of("4:null", "null:4"), rows("select e.id, y.id from (select id, dept_id from emp) e"
                + " left join Dept d on d.id = e.dept_id left join (select id from Dept) y on y.id = d.id where e.id = 4"
                + " union all select d.id, e.id from Dept d right join (select id, dept_id from emp) e on d.id = e.dept_id where e.id = 4"));
    }

    @Test
    @DisplayName("TABLE_PER_CLASS: find by id and the join from an owner read by primary key")
    void tablePerClass() throws SQLException {
        long scans = db.getFullScanCount();
        try (PreparedStatement ps = conn.prepareStatement(
                "select s1_0.id,s1_0.clazz_,s1_0.name,s1_0.r,s1_0.w from " + SHAPES + " s1_0 where s1_0.id=?")) {
            ps.setLong(1, 2);
            assertEquals(List.of("2:2:s2:null:20"), rows(ps));
            ps.setLong(1, 3);
            assertEquals(List.of("3:1:c3:30:null"), rows(ps));
            ps.setLong(1, 5);
            assertEquals(List.of(), rows(ps));
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "select o.id,s.id,s.name from Owner o left join " + SHAPES + " s on s.id=o.shape_id where o.id=?")) {
            ps.setLong(1, 1);
            assertEquals(List.of("1:3:c3"), rows(ps));
            ps.setLong(1, 3);
            assertEquals(List.of("3:null:null"), rows(ps));
            ps.setLong(1, 4);
            assertEquals(List.of("4:null:null"), rows(ps));
        }
        assertEquals(scans, db.getFullScanCount(), "neither query may read a whole table");
        assertEquals(List.of("1", "2", "3", "4"), rows("select id from " + SHAPES + " s order by id"));
        assertEquals(List.of("2", "4"), rows("select id from " + SHAPES + " s where s.clazz_ = 2"));
        assertEquals(List.of("1", "3"), rows("select id from " + SHAPES + " s where s.w is null"));
        assertEquals(1, st.executeUpdate("delete from Circle to_delete_ where to_delete_.id in (select s1_0.id from " + SHAPES
                + " s1_0 where s1_0.id=1)"));
        assertEquals(List.of("3"), rows("select id from Circle"));
    }

    @Test
    @DisplayName("VALUES is a table of its own")
    void values() throws SQLException {
        assertEquals(List.of("1:dup", "2:x"), rows("select excluded.id, excluded.name from (values (1,'dup'),(2,'x')) excluded(id,name)"));
        assertEquals(List.of("2:ops:x"), rows("select d.id, d.name, e.name from Dept d join (values (2,'x'),(5,'y')) e(id,name) on e.id=d.id"));
        assertEquals(List.of("1:null", "2.5:a"), rows("select c1, c2 from (values (1, null), (2.5, 'a')) v"));
        try (PreparedStatement ps = conn.prepareStatement("select v.id from (values (?,?)) v(id,name) where v.name = ?")) {
            ps.setLong(1, 7);
            ps.setString(2, "n");
            ps.setString(3, "n");
            assertEquals(List.of("7"), rows(ps));
        }
    }

    @Test
    @DisplayName("NULL is one value for a set operation, and columns of two types meet in a common one")
    void nullsAndTypes() throws SQLException {
        assertEquals(List.of("null"), rows("select null union select null"));
        assertEquals(List.of("null"), rows("select dept_id from emp where id = 4 intersect select salary from emp where id = 4"));
        assertEquals(List.of(), rows("select dept_id from emp where id = 4 except select null"));
        assertEquals(List.of("1", "2.5"), rows("select 1 union select 1.0 union select 2.5 order by 1"));
        assertEquals(List.of("1", "a"), rows("select 1 union select 'a' union select '1' order by 1"));
        try (ResultSet rs = st.executeQuery("select null as v, 1 as i, id as l from emp union all select salary, id, 2.5 from emp")) {
            assertEquals(Types.DECIMAL, rs.getMetaData().getColumnType(1));
            assertEquals(Types.BIGINT, rs.getMetaData().getColumnType(2));
            assertEquals(Types.DECIMAL, rs.getMetaData().getColumnType(3));
        }
        assertEquals(List.of("9", "10.00", "20.00", "30.00"), rows("select x.v from (select null as v from Dept) x where x.v is not null"
                + " union select 9 union select salary from emp where salary is not null order by 1"));
        assertEquals(List.of("2024-01-01 00:00:00.0"), rows("select cast('2024-01-01' as date) union select cast('2024-01-01 00:00:00' as timestamp)"));
        assertEquals(List.of("2"), rows("select x.v from (select id from emp union select '2') x(v) where x.v = '2'"));
    }

    @Test
    @DisplayName("EXISTS, IN, ANY and a scalar subquery take a union, each enclosing row its own")
    void subqueries() throws SQLException {
        assertEquals(List.of("1", "2"), rows("""
                select d.id from Dept d where exists (select 1 from emp e where e.dept_id = d.id and e.salary > 25
                union all select 1 from emp e where e.dept_id = d.id and e.name = 'bob') order by 1"""));
        assertEquals(List.of("1", "2", "9"), rows("select id from Dept where id in (select dept_id from emp union select 9) order by id"));
        assertEquals(List.of("9"), rows("select id from Dept where id not in (select dept_id from emp where dept_id is not null union select 0)"));
        assertEquals(List.of("1:3", "2:4", "9:9"), rows("""
                select d.id, (select max(x.v) from (select e.dept_id + 2 from emp e where e.dept_id = d.id union all select d.id) x(v))
                from Dept d order by d.id"""));
        assertEquals(List.of("1:20.00", "2:30.00", "9:null"), rows("""
                select d.id, (select max(x.s) from (select e.salary, e.dept_id from emp e) x(s, did) where x.did = d.id) from Dept d order by d.id"""));
        assertEquals(List.of("9"), rows("select id from Dept where id >= all (select id from emp union select id from Dept)"));
        assertEquals(List.of("2:b"), rows("select id, (select 'b' union select 'b') from Dept where (id, name) in (select 2, 'ops' union select 3, 'x')"));
        assertEquals(List.of("1"), rows("select id from Dept d where (select count(*) from (select e.id from emp e where e.dept_id = d.id) x) = 2"));
    }

    @Test
    @DisplayName("a derived table that reads no enclosing column is read once for all rows")
    void derivedRowsAreKept() throws SQLException {
        st.execute("create table n (id int, k int)");
        st.execute("insert into n (id, k) values " + IntStream.range(0, 200).mapToObj(i -> "(" + i + "," + i % 50 + ")").collect(Collectors.joining(",")));
        long scans = db.getFullScanCount();
        assertEquals(List.of("200"), rows("select count(*) from n where exists (select 1 from (select k from n union select k from n) x where x.k = n.id - n.id + n.k)"));
        assertTrue(db.getFullScanCount() - scans <= 3, "scans: " + (db.getFullScanCount() - scans));
        scans = db.getFullScanCount();
        assertEquals(List.of("4"), rows("select count(*) from n where exists (select 1 from " + SHAPES + " s where s.id = n.id)"));
        assertEquals(1, db.getFullScanCount() - scans, "each row looks its shapes up by primary key");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x.id = 2", "x.id in (1, 3, 3, 8)", "x.id between 2 and 3", "x.v > 15", "x.v is null", "x.v is not distinct from 30",
            "x.kind = 'c'", "x.kind = 'q' or x.id = 1", "x.nm like 's%'", "x.id = 2 and x.kind = 's' and x.nm = 's2'", "x.id = '3'",
            "x.id in (0, 1, 2, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18)", "x.v / 10 = 2",
            "x.v not in (0, 1, 2, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18)",
            "lower(x.nm) = 'c1'", "x.id = (select 4)", "not x.id < 3", "x.id = x.v / 10", "x.id = null", "1 = 0",
    })
    @DisplayName("a condition moved into the parts keeps the rows and their order")
    void movedConditionsKeepRows(String condition) throws SQLException {
        String inner = "select id, name, r, 'c' from Circle union all select id, name, w, 's' from Square";
        String moved = "select * from (" + inner + ") x(id, nm, v, kind) where " + condition;
        String unmoved = "select * from (select * from (" + inner + ") y offset 0) x(id, nm, v, kind) where " + condition;
        assertEquals(rows(unmoved), rows(moved));
        assertEquals(rows(unmoved), rows("select * from (select * from (" + inner + ") y) x(id, nm, v, kind) where " + condition));
        assertEquals(rows("select o.id, x.* from Owner o left join (select * from (" + inner + ") y offset 0) x(id, nm, v, kind) on x.id = o.shape_id where "
                        + condition),
                rows("select o.id, x.* from Owner o left join (" + inner + ") x(id, nm, v, kind) on x.id = o.shape_id where " + condition));
    }

    @Test
    @DisplayName("a condition stays outside of LIMIT, DISTINCT, GROUP BY and text of numbers that a UNION merged")
    void conditionsThatStayOutside() throws SQLException {
        assertEquals(List.of(), rows("select x.id from (select id from emp order by id fetch first 1 rows only) x where x.id = 2"));
        assertEquals(List.of("ann:2"), rows("select * from (select name, count(*) c from emp group by name) x where x.name = 'ann'"));
        assertEquals(List.of("ann"), rows("select * from (select distinct name from emp) x where x.name = 'ann'"));
        assertEquals(List.of(), rows("select * from (select cast(1.0 as decimal(5,1)) v from Dept union select cast(1.00 as decimal(5,2)) from Dept) x"
                + " where x.v || '' = '1.00'"));
        assertEquals(List.of("7"), rows("select x.v from (select 7) x(v) where x.v = 7"));
        assertEquals(List.of(), rows("select x.v from (select 7) x(v) where x.v = 8"));
    }

    @Test
    @DisplayName("FOR UPDATE locks the matching rows of the tables behind a UNION ALL, and only those")
    void forUpdateLocksRows() throws SQLException {
        String find = "select s1_0.id,s1_0.name from " + SHAPES + " s1_0 where s1_0.id=2 for update";
        conn.setAutoCommit(false);
        assertEquals(List.of("2:s2"), rows(find));
        try (Connection other = TestDb.connect(url); Statement otherSt = other.createStatement()) {
            other.setAutoCommit(false);
            assertEquals("55P03", assertThrows(SQLException.class, () -> otherSt.executeQuery(find + " nowait")).getSQLState());
            other.rollback();
            assertEquals("55P03", assertThrows(SQLException.class,
                    () -> otherSt.executeQuery("select id from Square where id=2 for update nowait")).getSQLState());
            other.rollback();
            try (ResultSet rs = otherSt.executeQuery("select id from " + SHAPES + " s for update skip locked")) {
                List<Long> free = new ArrayList<>();
                while (rs.next()) {
                    free.add(rs.getLong(1));
                }
                assertEquals(List.of(1L, 3L, 4L), free);
            }
            other.rollback();
            conn.commit();
            try (ResultSet rs = otherSt.executeQuery(find + " nowait")) {
                assertTrue(rs.next());
            }
            other.rollback();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select id from Circle union select id from Square for update",
            "select x.id from (select distinct id from Circle) x for update",
            "select x.c from (select count(*) from Circle) x(c) for update",
            "select count(*) from (select id from Circle) x for update",
            "select x.id from (select id from Circle) x fetch first 1 rows only for update",
            "select x.id from (select id from Circle) x where x.id + 0 = 1 for update",
            "select x.id from (select id from Circle) x join Square s on s.id = x.id for update",
            "select x.id from (values (1)) x(id) for update",
            "select x.id from (select id from Circle union all select 5) x for update",
    })
    @DisplayName("FOR UPDATE that cannot name the rows to lock is refused before it locks one")
    void forUpdateRefused(String sql) throws SQLException {
        conn.setAutoCommit(false);
        assertState("0A000", sql);
        try (Connection other = TestDb.connect(url); Statement otherSt = other.createStatement()) {
            other.setAutoCommit(false);
            assertTrue(otherSt.executeQuery("select id from Circle for update nowait").next());
            other.rollback();
        }
        conn.rollback();
    }

    @Test
    @DisplayName("rows of another transaction show up once it commits, in every part")
    void snapshot() throws SQLException {
        try (Connection other = TestDb.connect(url); Statement otherSt = other.createStatement()) {
            other.setAutoCommit(false);
            otherSt.executeUpdate("insert into Circle (id, name, r) values (5, 'c5', 50)");
            otherSt.executeUpdate("update Square set name = 'changed' where id = 2");
            otherSt.executeUpdate("delete from Square where id = 4");
            String all = "select s.id, s.name from " + SHAPES + " s order by 1";
            assertEquals(List.of("1:c1", "2:s2", "3:c3", "4:s4"), rows(all));
            assertEquals(List.of(), rows("select s.id from " + SHAPES + " s where s.id = 5"));
            other.commit();
            assertEquals(List.of("1:c1", "2:changed", "3:c3", "5:c5"), rows(all));
        }
    }

    @Test
    @DisplayName("NEXT VALUE FOR in a derived table is called once for each of its rows")
    void nextValue() throws SQLException {
        st.execute("create sequence sq start with 1");
        assertEquals(List.of("1:1", "2:2", "3:3", "4:4"), rows("select x.id, x.n from (select id, next value for sq from emp) x(id, n)"));
        assertEquals(List.of("4:8"), rows("select x.id, x.n from (select id, next value for sq from emp) x(id, n) where x.id = 4"));
        assertEquals(List.of("9", "10", "11"), rows("select (select x.n from (select next value for sq) x(n)) from Dept"));
        assertEquals(List.of("sq"), rows("select x.sequence_name from (select * from sequences) x"));
    }

    @Test
    @DisplayName("EXPLAIN names the parts of a derived table and the index each condition finds")
    @SuppressWarnings("unchecked")
    void explain() {
        Map<String, Object> plan = QueryExplainer.explain(db, "select o.id, s.name from Owner o left join (select id from Dept) d on d.id = o.id join "
                + SHAPES + " s on s.id = o.shape_id where s.id = 3 and s.clazz_ = 1 and o.id = 1 order by 1 limit 5", true);
        assertEquals("DERIVED_TABLE", plan.get("accessType"));
        List<String> kinds = ((List<Map<String, Object>>) plan.get("steps")).stream().map(step -> (String) step.get("kind")).toList();
        assertEquals(List.of("INDEX_SCAN", "JOIN", "SEQ_SCAN", "PROJECTION", "JOIN", "SET_OPERATION", "INDEX_SCAN", "SKIPPED", "SORT", "LIMIT"), kinds);
        assertEquals(1, ((Map<String, Object>) plan.get("analyze")).get("actualRows"));
        assertEquals("DERIVED_TABLE", QueryExplainer.explain(db, "select v.a from (values (1)) v(a)", false).get("accessType"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "42000|select id from emp union select id, name from Dept",
            "42000|select * from emp union select * from Dept",
            "42000|select x.a from (select id, name from Dept) x(a)",
            "42000|select x.a from (values (1, 2), (3)) x(a, b)",
            "42000|select id from Dept where id in (select id, name from Dept union select id, name from Dept)",
            "42000|select id from emp union",
            "42000|(select id from emp",
            "42701|select x.id from (select e.id, d.id from emp e join Dept d on d.id = e.dept_id) x",
            "42703|select x.nope from (select id from emp) x",
            "42703|select x.id from (select nope from emp) x",
            "42703|select d.id from Dept d join (select e.id from emp e where e.dept_id = d.id) x on true",
            "42P01|select x.id from (select id from nope union select 1) x",
            "0A000|select id from emp intersect all select id from Dept",
            "0A000|select id from emp except all select id from Dept",
            "0A000|select d.id from Dept d join lateral (select e.id from emp e) x on true",
    })
    @DisplayName("errors")
    void errors(String state, String sql) {
        assertState(state, sql);
    }

    @Test
    @DisplayName("a derived table keeps to the memory and the time that a join may take")
    void limits() throws SQLException {
        st.execute("create table n (id int)");
        st.execute("insert into n (id) values " + IntStream.range(0, 1000).mapToObj(i -> "(" + i + ")").collect(Collectors.joining(",")));
        String many = IntStream.range(0, 60).mapToObj(i -> "select id from n").collect(Collectors.joining(" union all "));
        assertEquals(List.of("60000"), rows("select count(*) from (" + many + ") x"));
        System.setProperty("seonsql.maxJoinMb", "1");
        try {
            assertState("53200", "select count(*) from (" + many + ") x");
        } finally {
            System.clearProperty("seonsql.maxJoinMb");
        }
        st.setQueryTimeout(1);
        assertState("57014", "select count(*) from (select a.id from n a) x join (select b.id from n b) y on true"
                + " join (select c.id from n c) z on x.id + y.id + z.id < 0");
    }

    private List<String> rows(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return read(rs);
        }
    }

    private static List<String> rows(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            return read(rs);
        }
    }

    private static List<String> read(ResultSet rs) throws SQLException {
        List<String> found = new ArrayList<>();
        int width = rs.getMetaData().getColumnCount();
        while (rs.next()) {
            StringBuilder row = new StringBuilder();
            for (int i = 1; i <= width; i++) {
                row.append(i == 1 ? "" : ":").append(rs.getString(i));
            }
            found.add(row.toString());
        }
        return found;
    }

    private void assertState(String state, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.executeQuery(sql), sql);
        assertEquals(state, e.getSQLState(), sql + ": " + e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "k", "d", "m", "s"})
    @DisplayName("a long IN list finds the same rows as one comparison for each value")
    void longInList(String column) throws SQLException {
        // given
        st.execute("create table many (id int primary key, k bigint, d double, m decimal(8,2), s varchar(5))");
        st.execute("insert into many values " + IntStream.range(0, 60)
                .mapToObj(i -> i % 7 == 0 ? "(" + i + ",null,null,null,null)" : "(%d,%d,%d.5,%d.50,'%d')".formatted(i, i, i, i, i))
                .collect(Collectors.joining(",")));
        String literal = "d".equals(column) || "m".equals(column) ? "%d.500" : "s".equals(column) ? "'%d'" : "%d";
        List<String> values = IntStream.range(0, 40).mapToObj(i -> literal.formatted(i * 2)).toList();
        String anyOf = values.stream().map(v -> column + " = " + v).collect(Collectors.joining(" or "));
        for (String extra : List.of("", ", null")) {
            for (String not : List.of("", "not ")) {
                // when
                List<String> found = rows("select id from many where " + column + " " + not + "in (" + String.join(",", values) + extra
                        + ") order by id");
                // then
                assertEquals(rows("select id from many where " + not + "(" + anyOf + (extra.isEmpty() ? "" : " or " + column + " = null")
                        + ") order by id"), found);
            }
        }
    }
}

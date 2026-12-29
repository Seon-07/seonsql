package com.seon.seonsql.engine;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class RowIdTest extends BulkDmlTestSupport {
    private static final String DEV_ROWS = "exists (select 1 from emp e join dept d on d.id = e.dept_id"
            + " where d.name = 'dev' and t._rowid_ = e._rowid_)";

    @Test
    @DisplayName("행마다 다른 BIGINT로 읽히고 *와 메타데이터에는 나오지 않는다")
    void isReadOnlyByName() throws SQLException {
        assertEquals("4,4", rows("select count(distinct _rowid_), count(e._rowid_) from emp e"));
        assertEquals("1,a,1,31", rows("select * from emp where _rowid_ = (select _rowid_ from emp where id = 1)"));
        assertEquals("1,a,1,31", rows("select e.* from emp e where e._rowid_ is not null and id = 1"));
        try (ResultSet columns = conn.getMetaData().getColumns(null, null, "emp", "\\_rowid\\_")) {
            assertFalse(columns.next());
        }
        assertFails("42703", "insert into emp (id, _rowid_) values (9, 9)");
        assertFails("42703", "update emp set _rowid_ = 9");
    }

    @Test
    @DisplayName("그 이름의 컬럼이 있으면 그 컬럼을 읽고 쓴다")
    void givesWayToAColumn() throws SQLException {
        st.execute("create table own (id int primary key, _rowid_ varchar(5))");
        st.execute("insert into own values (1, 'x'), (2, 'y')");

        assertEquals(1, st.executeUpdate("update own o set _rowid_ = 'z' where o._rowid_ = 'y'"));

        assertEquals("1,x 2,z", rows("select * from own order by _rowid_"));
        assertEquals("x", rows("select _rowid_ from own where id = 1"));
    }

    @ParameterizedTest
    @DisplayName("행이 없는 값은 오류 없이 아무 행도 찾지 않는다")
    @ValueSource(strings = {"-1", "0 - 4096", "9223372036854775807", "8796093022207", "4095", "123456789", "1e30", "0.5", "null",
            "(select max(_rowid_) from dept) + 1", "(select _rowid_ from other where id = 1)"})
    void findsNothingForOtherNumbers(String number) throws SQLException {
        st.execute("create table other (id int primary key)");
        st.execute("insert into other values (1)");

        assertEquals("", rows("select id from emp where _rowid_ = " + number));
        assertEquals(0, st.executeUpdate("delete from emp where _rowid_ = " + number));
        assertEquals("0", rows("select count(e.id) from (select " + number + " as r) x left join emp e on e._rowid_ = x.r"));
    }

    @Test
    @DisplayName("지워진 행과 고쳐서 옮겨 간 행의 옛 번호는 찾지 않는다")
    void doesNotFindOldVersions() throws SQLException {
        conn.setAutoCommit(false);
        String first = rows("select _rowid_ from emp where id = 1");
        String second = rows("select _rowid_ from emp where id = 2");
        st.executeUpdate("delete from emp where id = 1");
        st.executeUpdate("update emp set name = 'moved' where id = 2");

        assertEquals("", rows("select id from emp where _rowid_ in (" + first + ", " + second + ")"));
    }

    @Test
    @DisplayName("번호로 찾을 때 테이블 전체를 읽지 않는다")
    void readsOneRow() throws SQLException {
        for (int size = 4; size < 4000; size *= 2) {
            st.executeUpdate("insert into emp (id, dept_id) select id + " + size + ", 2 from emp");
        }
        String number = rows("select _rowid_ from emp where id = 3000");
        long scans = db.getFullScanCount();

        assertEquals("3000", rows("select id from emp where _rowid_ = " + number));
        assertEquals("3000", rows("select e.id from (select " + number + " as r) x join emp e on e._rowid_ = x.r"));
        st.executeUpdate("update emp set age = 1 where _rowid_ = " + number);
        assertEquals(scans, db.getFullScanCount());

        st.executeUpdate("delete from emp t where " + DEV_ROWS);
        assertEquals(scans + 2, db.getFullScanCount(), "only the subquery reads all of emp and dept, each only once");
    }

    @Test
    @DisplayName("연관 조건이 든 DELETE와 UPDATE가 맞는 행만 바꾼다")
    void changesRowsOfASubquery() throws SQLException {
        assertEquals(2, st.executeUpdate("update emp t set age = t.age + 100 where " + DEV_ROWS));
        assertEquals("1,131 2,132 3,33 4,34", rows("select id, age from emp order by id"));

        assertEquals(1, st.executeUpdate("delete from emp t where " + DEV_ROWS + " and t.id > 1"));
        assertEquals("1 3 4", rows("select id from emp order by id"));

        assertEquals(1, st.executeUpdate("delete from emp t where exists (select 1 from emp e join dept d on d.id = e.dept_id"
                + " where e.age > t.dept_id + 100 and t._rowid_ = e._rowid_)"));
        assertEquals("3 4", rows("select id from emp order by id"));

        assertEquals(1, st.executeUpdate("delete from emp t where not exists (select 1 from emp e join dept d on d.id = e.dept_id"
                + " where t._rowid_ = e._rowid_)"));
        assertEquals("3", rows("select id from emp order by id"));
    }

    @Test
    @DisplayName("다른 트랜잭션이 고친 행은 기다린 뒤 새 값으로 조건을 다시 확인한다")
    void followsRowsThatMoved() throws Exception {
        try (Connection other = TestDb.connect(url); Statement change = other.createStatement()) {
            other.setAutoCommit(false);
            change.executeUpdate("update emp set age = 90 where id = 1");
            change.executeUpdate("update emp set age = 1 where id = 2");
            CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> {
                try {
                    return st.executeUpdate("update emp t set name = 'old', age = age + 1 where age > 30 and " + DEV_ROWS);
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            TimeUnit.MILLISECONDS.sleep(200);
            assertFalse(waiting.isDone());
            other.commit();

            assertEquals(1, waiting.get(10, TimeUnit.SECONDS));
        }
        assertEquals("1,old,91 2,b,1", rows("select id, name, age from emp where id < 3 order by id"));
    }

    @ParameterizedTest
    @DisplayName("번호와 행의 자리는 서로 바뀐다")
    @CsvSource({"0, 0", "0, 1021", "1, 0", "2147483647, 4095"})
    void convertsBothWays(int page, int slot) {
        RecordId rid = new RecordId(page, slot);

        assertEquals(rid, RecordId.ofLong(rid.asLong()));
        assertNull(RecordId.ofLong(-1));
        assertNull(RecordId.ofLong(1L << 43));
    }

    @Test
    @DisplayName("정렬, 집계, FOR UPDATE, 조인에서도 읽는다")
    void worksInEveryPartOfASelect() throws SQLException {
        assertEquals("true", rows("select min(_rowid_) < max(_rowid_) from emp"));
        assertEquals("4", rows("select count(*) from (select id from emp order by _rowid_ desc limit 9) x"));
        assertEquals("1,1 2,2 3,3 4,4", rows("select a.id, b.id from emp a join emp b on a._rowid_ = b._rowid_ order by 1"));
        assertEquals("1,null 2,1", rows("select a.id, b.id from emp a left join emp b on b._rowid_ = a._rowid_ and b.id < 0"
                + " where a.id = 1 union all select 2, count(*) from emp where _rowid_ = (select _rowid_ from emp where id = 3)"));
        conn.setAutoCommit(false);
        assertEquals("true", rows("select _rowid_ = (select _rowid_ from emp where id = 2) from emp where id = 2 for update"));
        conn.commit();
    }
}

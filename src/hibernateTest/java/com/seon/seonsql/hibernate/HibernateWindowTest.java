package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** HQL window functions, with the values H2 2.3.232 gives for them. */
@Timeout(120)
class HibernateWindowTest {
    @Entity(name = "Emp")
    static class Emp {
        @Id
        Long id;
        String status;
        Integer age;
        BigDecimal pay;

        Emp() {
        }

        Emp(long id, String status, Integer age, String pay) {
            this.id = id;
            this.status = status;
            this.age = age;
            this.pay = new BigDecimal(pay);
        }
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        Configuration cfg = new Configuration();
        cfg.addAnnotatedClass(Emp.class);
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        factory = cfg.buildSessionFactory();
        factory.inTransaction(session -> {
            session.persist(new Emp(1, "A", 20, "100.25"));
            session.persist(new Emp(2, "B", 30, "200.25"));
            session.persist(new Emp(3, "A", 25, "300.25"));
            session.persist(new Emp(4, "A", 20, "400.25"));
            session.persist(new Emp(5, "B", null, "500.25"));
        });
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    @ParameterizedTest
    @DisplayName("HQL 윈도 함수")
    @CsvSource(delimiter = '|', value = {
            "row_number() over (partition by e.status order by e.id desc)|3,2,2,1,1",
            "rank() over (partition by e.status order by e.age)|1,2,3,1,1",
            "dense_rank() over (order by e.age desc nulls last)|3,1,2,3,4",
            "percent_rank() over (order by e.id)|0.0,0.25,0.5,0.75,1.0",
            "ntile(2) over (order by e.id)|1,1,1,2,2",
            "lag(e.id) over (order by e.id)|null,1,2,3,4",
            "lead(e.id, 2, 0L) over (order by e.id)|3,4,5,0,0",
            "first_value(e.pay) over (partition by e.status order by e.id)|100.25,200.25,100.25,100.25,200.25",
            "nth_value(e.id, 2) over (order by e.id)|null,2,2,2,2",
            "sum(e.age) over (partition by e.status)|65,30,65,65,30",
            "sum(e.pay) over (order by e.id rows unbounded preceding)|100.25,300.50,600.75,1001.00,1501.25",
            "sum(e.id) over (order by e.id rows between 1 preceding and 1 following)|3,6,9,12,9",
            "max(e.id) over (order by e.id range between unbounded preceding and unbounded following)|5,5,5,5,5",
            "count(*) filter (where e.age > 20) over ()|2,2,2,2,2",
            "avg(e.age) over (partition by e.status order by e.id)|20.0,30.0,22.5,21.6666666667,30.0",
            "coalesce(sum(e.age) over (order by e.id), 0) + 1|21,51,76,96,96"
    })
    void windowFunctions(String function, String expected) {
        List<Object[]> rows = factory.fromSession(session ->
                session.createSelectionQuery("select e.id, " + function + " from Emp e order by e.id", Object[].class).getResultList());
        assertEquals(expected, rows.stream().map(row -> String.valueOf(row[1])).collect(Collectors.joining(",")));
    }

    @ParameterizedTest
    @DisplayName("그룹 위, 파생 테이블 안, CTE, ORDER BY 의 윈도 함수")
    @CsvSource(delimiter = '|', value = {
            "select e.status, rank() over (order by sum(e.age) desc), sum(count(e.id)) over () from Emp e group by e.status order by e.status"
                    + "|A:1:5 B:2:5",
            "select t.id, t.rn from (select x.id as id, row_number() over (partition by x.status order by x.id desc) as rn from Emp x) t"
                    + " where t.rn = 1 order by t.id|4:1 5:1",
            "with t as (select x.id as id, row_number() over (partition by x.status order by x.id) as rn from Emp x)"
                    + " select t.id, t.rn from t t where t.rn <= 1 order by t.id|1:1 2:1",
            "select e.id, e.status from Emp e order by row_number() over (order by e.id desc)|5:B 4:A 3:A 2:B 1:A"
    })
    void inOtherPlaces(String hql, String expected) {
        List<Object[]> rows = factory.fromSession(session -> session.createSelectionQuery(hql, Object[].class).getResultList());
        assertEquals(expected, rows.stream().map(row -> Arrays.stream(row).map(String::valueOf).collect(Collectors.joining(":")))
                .collect(Collectors.joining(" ")));
    }

    @Test
    @DisplayName("파라미터와 페이지")
    void parametersAndPage() {
        List<Object[]> rows = factory.fromSession(session -> session.createSelectionQuery(
                        "select e.id, row_number() over (order by e.id + :shift desc) from Emp e where e.age >= :age order by e.id", Object[].class)
                .setParameter("shift", 5L).setParameter("age", 20).setFirstResult(1).setMaxResults(2).getResultList());
        assertEquals("2:3 3:2", rows.stream().map(row -> row[0] + ":" + row[1]).collect(Collectors.joining(" ")));
    }
}

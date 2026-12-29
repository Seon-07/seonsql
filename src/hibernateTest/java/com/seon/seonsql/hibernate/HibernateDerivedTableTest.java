package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.ManyToOne;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Mappings and HQL that Hibernate turns into UNION ALL, set operations and derived tables. */
@Timeout(120)
class HibernateDerivedTableTest {
    @Entity(name = "Shape")
    @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
    abstract static class Shape {
        @Id
        Long id;
        String name;
    }

    @Entity(name = "Circle")
    static class Circle extends Shape {
        Integer r;
    }

    @Entity(name = "Square")
    static class Square extends Shape {
        Integer w;
    }

    @Entity(name = "Owner")
    static class Owner {
        @Id
        Long id;
        @ManyToOne(fetch = FetchType.EAGER)
        Shape shape;
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl() + ";mode=h2";
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Shape.class, Circle.class, Square.class, Owner.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        factory = cfg.buildSessionFactory();
        factory.inTransaction(s -> {
            for (long id = 1; id <= 3; id++) {
                Circle circle = new Circle();
                circle.id = id;
                circle.name = "c" + id;
                circle.r = (int) id * 10;
                s.persist(circle);
                Square square = new Square();
                square.id = id + 10;
                square.name = id == 3 ? "c1" : "s" + id;
                square.w = (int) id;
                s.persist(square);
                Owner owner = new Owner();
                owner.id = id;
                owner.shape = id == 1 ? circle : id == 2 ? square : null;
                s.persist(owner);
            }
        });
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("TABLE_PER_CLASS entities are found by id, listed, joined, changed and removed through their superclass")
    void tablePerClass() {
        factory.inTransaction(s -> {
            assertEquals(20, assertInstanceOf(Circle.class, s.find(Shape.class, 2L)).r);
            assertEquals(1, assertInstanceOf(Square.class, s.find(Shape.class, 11L)).w);
            assertNull(s.find(Shape.class, 99L));
            assertEquals(List.of(1L, 2L, 3L, 11L, 12L, 13L), s.createSelectionQuery("from Shape s order by s.id", Shape.class)
                    .getResultList().stream().map(shape -> shape.id).toList());
            assertEquals(List.of(12L), s.createSelectionQuery("select s.id from Shape s where type(s) = Square and s.name = 's2'", Long.class)
                    .getResultList());
        });
        factory.inTransaction(s -> {
            assertInstanceOf(Circle.class, s.find(Owner.class, 1L).shape);
            assertInstanceOf(Square.class, s.find(Owner.class, 2L).shape);
            assertNull(s.find(Owner.class, 3L).shape);
            assertEquals(List.of("c1", "s2"), s.createSelectionQuery("select o.shape.name from Owner o order by o.id", String.class).getResultList());
        });
        factory.inTransaction(s -> {
            s.find(Shape.class, 3L).name = "changed";
            s.remove(s.find(Shape.class, 13L));
        });
        factory.inTransaction(s -> {
            assertEquals("changed", s.find(Shape.class, 3L).name);
            assertNull(s.find(Shape.class, 13L));
            assertEquals(1, s.createMutationQuery("delete from Shape s where s.id = 3").executeUpdate());
            assertEquals(4L, s.createSelectionQuery("select count(s) from Shape s", Long.class).getSingleResult());
        });
    }

    @Test
    @DisplayName("PESSIMISTIC_WRITE on a TABLE_PER_CLASS superclass locks the row in the table of the entity")
    void pessimisticWrite() {
        factory.inTransaction(s -> {
            assertInstanceOf(Square.class, s.find(Shape.class, 11L, LockModeType.PESSIMISTIC_WRITE));
            assertEquals("55P03", assertThrows(SQLException.class, () -> lockSquare(11)).getSQLState());
            assertDoesNotThrow(() -> lockSquare(12));
        });
    }

    private void lockSquare(long id) throws SQLException {
        try (Connection other = TestDb.connect(url); Statement st = other.createStatement()) {
            other.setAutoCommit(false);
            try {
                st.executeQuery("select id from Square where id = " + id + " for update nowait");
            } finally {
                other.rollback();
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "c1,c2,c3,s1,s2|(select c.name from Circle c union select s.name from Square s) order by 1",
            "c1,c1,c2,c3,s1,s2|(select c.name from Circle c union all select s.name from Square s) order by 1",
            "c1|select c.name from Circle c intersect select s.name from Square s",
            "c2,c3|select c.name from Circle c except select s.name from Square s order by 1",
            "c2,c3|(select c.name from Circle c union (select s.name from Square s order by 1 limit 1)) order by 1 offset 1 rows fetch first 2 rows only",
            "c2,c3|select x.n from (select c.name as n, count(c.id) as c, sum(c.r) as t from Circle c group by c.name) x where x.c = 1 and x.t > 10 order by x.n",
            "c1,c1,s2|select l.nm from Owner o join lateral (select s.name as nm from Shape s where s.id = o.shape.id order by s.id limit 1) l order by o.id",
            "c1|select o.shape.name from Owner o where exists (select 1 from Circle c where c.id = o.shape.id union all select 1 from Square s where s.w = 77)",
            "c1,c2,c3,s1,s2|select coalesce(c.name, s.name) from Circle c full join Square s on s.name = c.name order by 1",
    })
    @DisplayName("HQL set operations, derived tables, lateral and full joins")
    void queries(String expected, String hql) {
        factory.inTransaction(s -> assertEquals(Arrays.asList(expected.split(",")), s.createSelectionQuery(hql, String.class).getResultList()));
    }
}

package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.SecondaryTable;
import jakarta.persistence.Table;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The global temporary tables that Hibernate creates for JOINED inheritance and secondary tables, however it is started. */
@Timeout(120)
class HibernateTemporaryTableTest {
    enum Kind {
        A,
        B
    }

    @Entity(name = "Animal")
    @Table(name = "animal")
    @Inheritance(strategy = InheritanceType.JOINED)
    static class Animal {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        String name;
    }

    @Entity(name = "Dog")
    @Table(name = "dog")
    static class Dog extends Animal {
        Integer age;
    }

    @Entity(name = "Item")
    @Table(name = "item")
    @SecondaryTable(name = "item_text")
    static class Item {
        @Id
        Long id;
        BigDecimal price;
        Instant soldAt;
        Kind kind;
        byte[] picture;
        @Column(table = "item_text")
        String text;
    }

    @TempDir
    Path dir;

    private String url;

    @BeforeEach
    void setUp() {
        url = TestDb.fileUrl(dir, "db") + ";mode=h2";
    }

    @AfterEach
    void tearDown() throws SQLException {
        TestDb.closeDatabase(url);
    }

    private SessionFactory open(String ddl, boolean isDropped) {
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Animal.class, Dog.class, Item.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url);
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", ddl);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        cfg.setProperty("hibernate.query.mutation_strategy.global_temporary.drop_tables", String.valueOf(isDropped));
        return cfg.buildSessionFactory();
    }

    private static void persistDog(SessionFactory factory) {
        factory.inTransaction(s -> {
            Dog dog = new Dog();
            dog.name = "rex";
            dog.age = 3;
            s.persist(dog);
        });
    }

    /** Fills, reads and empties the tables as a bulk change does, by the names Hibernate gave them. */
    private static void useTemporaryTables(SessionFactory factory) {
        factory.inTransaction(s -> {
            for (String sql : List.of("insert into HTE_Dog(name,age) values ('a',1), ('b',2)",
                    "update HTE_Dog hte_tmp set id=5 where HTE_IDENTITY=1", "insert into HT_Animal(id) values (1)",
                    "update Dog d1_0 set age=9 where id in (select temptable_.id from HT_Animal temptable_)",
                    "insert into HT_Item(id) values (1)",
                    "delete from item_text to_delete_ where to_delete_.id in (select temptable_.id from HT_Item temptable_)")) {
                s.createNativeMutationQuery(sql).executeUpdate();
            }
            NativeQuery<Long> keys = s.createNativeQuery("select HTE_IDENTITY from HTE_Dog hte_tmp order by HTE_IDENTITY", Long.class);
            assertEquals(List.of(1L, 2L), keys.list());
            for (String table : List.of("HTE_Dog", "HT_Animal", "HT_Item", "HTE_Item")) {
                s.createNativeMutationQuery("delete from " + table).executeUpdate();
            }
        });
        List<Integer> ages = factory.fromTransaction(s -> s.createSelectionQuery("select d.age from Dog d where d.id = 1", Integer.class)
                .list());
        assertEquals(List.of(9), ages);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a second and a third SessionFactory start with update and validate and find the tables usable")
    void reopened(boolean isDropped) throws SQLException {
        try (SessionFactory factory = open("create", isDropped)) {
            persistDog(factory);
            useTemporaryTables(factory);
        }
        for (String ddl : List.of("update", "validate", "none")) {
            try (SessionFactory factory = open(ddl, isDropped)) {
                useTemporaryTables(factory);
            }
        }
        TestDb.closeDatabase(url);
        try (SessionFactory factory = open("validate", isDropped)) {
            useTemporaryTables(factory);
        }
    }

    @Test
    @DisplayName("two SessionFactories share the definitions but no rows, and one may close while the other goes on")
    void sideBySide() throws SQLException {
        try (SessionFactory first = open("create", false)) {
            persistDog(first);
            try (SessionFactory second = open("update", false)) {
                first.inTransaction(s -> {
                    s.createNativeMutationQuery("insert into HT_Animal(id) values (1)").executeUpdate();
                    useTemporaryTables(second);
                    assertEquals(1L, s.createNativeQuery("select count(*) from HT_Animal", Long.class).getSingleResult());
                });
            }
            useTemporaryTables(first);
            try (Connection conn = TestDb.connect(url); ResultSet tables = conn.getMetaData().getTables(null, null, "HT%", null)) {
                assertFalse(tables.next());
            }
        }
    }
}

package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.Comment;
import org.hibernate.annotations.SoftDelete;
import org.hibernate.cfg.Configuration;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.exception.ConstraintViolationException.ConstraintKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Mappings and calls of Hibernate that need a certain part of the driver: Lobs, savepoints, error numbers, comments. */
@Timeout(120)
class HibernateFeatureTest {
    @Entity(name = "Document")
    static class Document {
        @Id
        Long id;
        @Lob
        String text;
        @Lob
        byte[] data;
    }

    @Entity(name = "Removable")
    @SoftDelete
    static class Removable {
        @Id
        Long id;
        String name;
    }

    @Entity(name = "Item")
    @Table(name = "item", uniqueConstraints = @UniqueConstraint(name = "uq_item_code", columnNames = "code"))
    @Comment("Items of the shop")
    static class Item {
        @Id
        Long id;
        @Column(nullable = false)
        @Comment("Code of the item")
        String code;

        Item() {
        }

        Item(long id, String code) {
            this.id = id;
            this.code = code;
        }
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl();
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Document.class, Removable.class, Item.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", "create");
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        factory = cfg.buildSessionFactory();
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("@Lob String and byte[] are stored, read and updated, also as null and beyond a megabyte")
    void lobs() {
        // given
        String text = "\uD55C\uAE00".repeat(600_000);
        byte[] data = new byte[1_200_000];
        data[7] = -1;
        factory.inTransaction(s -> {
            Document full = new Document();
            full.id = 1L;
            full.text = text;
            full.data = data;
            s.persist(full);
            Document empty = new Document();
            empty.id = 2L;
            s.persist(empty);
        });

        // when
        factory.inTransaction(s -> {
            Document full = s.find(Document.class, 1L);
            assertEquals(text, full.text);
            assertArrayEquals(data, full.data);
            full.text = "changed";
            full.data = new byte[] {1, 2, 3};
            Document empty = s.find(Document.class, 2L);
            assertNull(empty.text);
            assertNull(empty.data);
            empty.text = "";
            empty.data = new byte[0];
        });

        // then
        factory.inTransaction(s -> {
            assertEquals("changed", s.find(Document.class, 1L).text);
            assertArrayEquals(new byte[] {1, 2, 3}, s.find(Document.class, 1L).data);
            assertEquals("", s.find(Document.class, 2L).text);
            assertArrayEquals(new byte[0], s.find(Document.class, 2L).data);
        });
    }

    @Test
    @DisplayName("@SoftDelete creates its schema with comments, and a removed entity stays as a row but is not found")
    void softDelete() {
        // given
        factory.inTransaction(s -> {
            for (long id = 1; id <= 2; id++) {
                Removable entity = new Removable();
                entity.id = id;
                s.persist(entity);
            }
        });

        // when
        factory.inTransaction(s -> s.remove(s.find(Removable.class, 1L)));

        // then
        factory.inTransaction(s -> {
            assertNull(s.find(Removable.class, 1L));
            assertEquals(List.of(2L), s.createSelectionQuery("select r.id from Removable r", Long.class).getResultList());
            assertEquals(2L, s.createNativeQuery("select count(*) from Removable", Long.class).getSingleResult());
        });
    }

    @Test
    @DisplayName("A JDBC savepoint, as Spring sets one for NESTED, undoes only the inner part of a Hibernate transaction")
    void savepoint() {
        // when
        factory.inTransaction(s -> {
            s.persist(new Item(1, "outer"));
            s.flush();
            Savepoint savepoint = s.doReturningWork(connection -> connection.setSavepoint("nested"));
            s.persist(new Item(2, "inner"));
            s.flush();
            s.clear();
            s.doWork(connection -> {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            });
            s.persist(new Item(3, "inner"));
        });

        // then
        assertEquals(List.of("outer", "inner"), factory.fromTransaction(s ->
                s.createSelectionQuery("select i.code from Item i order by i.id", String.class).getResultList()));
    }

    @Test
    @DisplayName("A lock that is not free in time is a LockTimeoutException, and the transaction goes on")
    void lockTimeout() {
        // given
        factory.inTransaction(s -> s.persist(new Item(1, "a")));

        factory.inTransaction(holder -> {
            holder.find(Item.class, 1L, LockModeType.PESSIMISTIC_WRITE);
            factory.inTransaction(s -> {
                // when
                RuntimeException failure = assertThrows(RuntimeException.class, () -> s.find(Item.class, 1L,
                        LockModeType.PESSIMISTIC_WRITE, Map.of("jakarta.persistence.lock.timeout", 0)));

                // then
                Throwable cause = assertInstanceOf(LockTimeoutException.class, failure).getCause();
                assertInstanceOf(org.hibernate.exception.LockTimeoutException.class, cause);
                assertEquals("a", s.find(Item.class, 1L).code);
            });
        });
    }

    @Test
    @DisplayName("Constraint violations have their kind")
    void violationKinds() {
        // given
        factory.inTransaction(s -> s.persist(new Item(1, "a")));

        // when
        ConstraintViolationException notNull = violation("insert into item (id, code) values (2, null)");
        ConstraintViolationException unique = violation("insert into item (id, code) values (2, 'a')");

        // then
        assertEquals(ConstraintKind.NOT_NULL, notNull.getKind());
        assertEquals(23502, notNull.getErrorCode());
        assertEquals(ConstraintKind.UNIQUE, unique.getKind());
        assertEquals(23505, unique.getErrorCode());
    }

    private ConstraintViolationException violation(String sql) {
        return assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.createNativeMutationQuery(sql).executeUpdate()));
    }
}

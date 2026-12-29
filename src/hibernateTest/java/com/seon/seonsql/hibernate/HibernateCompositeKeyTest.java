package com.seon.seonsql.hibernate;

import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinColumns;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.cfg.Configuration;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.exception.ConstraintViolationException.ConstraintKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Entities that reference an entity with a composite id, and the constraint names Hibernate reads from violations. */
@Timeout(120)
class HibernateCompositeKeyTest {
    @Embeddable
    record OrdId(int shop, long no) {
    }

    @Entity(name = "Ord")
    @Table(name = "ord")
    static class Ord {
        @EmbeddedId
        OrdId id;
        String memo;
    }

    @Entity(name = "Line")
    @Table(name = "line", uniqueConstraints = @UniqueConstraint(name = "uq_line_code", columnNames = "code"))
    @Check(name = "ck_line_qty", constraints = "qty > 0")
    static class Line {
        @Id
        Long id;
        @Column(nullable = false)
        String code;
        int qty = 1;
        @ManyToOne
        @JoinColumns(value = {@JoinColumn(name = "ord_no", referencedColumnName = "no"),
                @JoinColumn(name = "ord_shop", referencedColumnName = "shop")}, foreignKey = @ForeignKey(name = "fk_line_ord"))
        Ord ord;
    }

    @Entity(name = "Note")
    @Table(name = "note")
    static class Note {
        @Id
        Long id;
        @ManyToOne
        @OnDelete(action = OnDeleteAction.CASCADE)
        Ord ord;
        @ManyToOne
        Rate rate;
    }

    record RateId(String currency, int year_no) {
    }

    @Entity(name = "Rate")
    @Table(name = "rate")
    @IdClass(RateId.class)
    static class Rate {
        @Id
        String currency;
        @Id
        int year_no;
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl();
        factory = factory("create");
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("update and validate accept the schema of create and add no foreign key again")
    void schema() throws SQLException {
        // given
        List<String> created = foreignKeys();

        // when
        for (String action : List.of("update", "validate", "update")) {
            factory.close();
            factory = factory(action);
        }

        // then
        assertEquals(created, foreignKeys());
        assertEquals(6, created.size(), created.toString());
        assertEquals(List.of("fk_line_ord|line|ord_no|no|2", "fk_line_ord|line|ord_shop|shop|1"),
                created.stream().filter(k -> k.startsWith("fk_line_ord")).toList());
    }

    @Test
    @DisplayName("an entity with a reference to a composite id is stored, found through it, changed and deleted")
    void crud() {
        // given
        storeOrders();

        // when / then
        factory.inTransaction(s -> {
            Line line = s.find(Line.class, 1L);
            assertEquals(new OrdId(1, 10), line.ord.id);
            assertEquals(List.of(1L), s.createSelectionQuery("select l.id from Line l join l.ord o where o.memo = 'first'", Long.class).getResultList());
            assertEquals(List.of(1L), s.createSelectionQuery("select l.id from Line l where l.ord = :o", Long.class)
                    .setParameter("o", line.ord).getResultList());
            line.ord = s.find(Ord.class, new OrdId(2, 10));
        });
        factory.inTransaction(s -> s.remove(s.find(Ord.class, new OrdId(1, 10))));
        factory.inTransaction(s -> {
            assertNull(s.find(Note.class, 1L));
            assertEquals(new OrdId(2, 10), s.find(Line.class, 1L).ord.id);
            s.remove(s.find(Line.class, 1L));
            s.flush();
            s.remove(s.find(Ord.class, new OrdId(2, 10)));
        });
        assertEquals(List.of(), factory.fromTransaction(s -> s.createSelectionQuery("select o.memo from Ord o", String.class).getResultList()));
    }

    @Test
    @DisplayName("getConstraintName() is the name of the violated key, check or column")
    void constraintNames() {
        // given
        storeOrders();

        // when / then
        assertViolation(ConstraintKind.FOREIGN_KEY, "fk_line_ord", "insert into line (id, code, qty, ord_shop, ord_no) values (2, 'b', 1, 9, 9)");
        assertViolation(ConstraintKind.FOREIGN_KEY, "fk_line_ord", "delete from ord where shop = 1");
        assertViolation(ConstraintKind.UNIQUE, "uq_line_code", "insert into line (id, code, qty) values (2, 'a', 1)");
        assertViolation(ConstraintKind.UNIQUE, "PK_line", "insert into line (id, code, qty) values (1, 'b', 1)");
        assertViolation(ConstraintKind.CHECK, "ck_line_qty", "insert into line (id, code, qty) values (2, 'b', 0)");
        assertViolation(ConstraintKind.NOT_NULL, "code", "insert into line (id, code, qty) values (2, null, 1)");
    }

    @Test
    @DisplayName("findMultiple of composite ids reads no table as a whole, for @EmbeddedId and @IdClass")
    void findMultiple() throws SQLException {
        // given
        factory.inTransaction(s -> {
            for (int i = 0; i < 300; i++) {
                Ord ord = new Ord();
                ord.id = new OrdId(i % 3, i);
                ord.memo = "memo" + i;
                s.persist(ord);
                Rate rate = new Rate();
                rate.currency = "C" + i;
                rate.year_no = 2026;
                s.persist(rate);
            }
        });
        try (Connection con = TestDb.connect(url)) {
            SeonDatabase db = con.unwrap(SeonConnection.class).getDatabase();
            long scans = db.getFullScanCount();

            // when
            List<Ord> orders = factory.fromSession(s -> s.findMultiple(Ord.class, List.of(new OrdId(1, 7), new OrdId(2, 7), new OrdId(2, 299))));
            List<Rate> rates = factory.fromSession(s -> s.findMultiple(Rate.class, List.of(new RateId("C9", 2026), new RateId("C5", 2026))));

            // then
            assertEquals(Arrays.asList("memo7", null, "memo299"), orders.stream().map(o -> o == null ? null : o.memo).toList());
            assertEquals(List.of("C9", "C5"), rates.stream().map(r -> r.currency).toList());
            assertEquals(scans, db.getFullScanCount());
        }
    }

    private void storeOrders() {
        factory.inTransaction(s -> {
            for (int shop = 1; shop <= 2; shop++) {
                Ord ord = new Ord();
                ord.id = new OrdId(shop, 10);
                ord.memo = shop == 1 ? "first" : "second";
                s.persist(ord);
            }
            Rate rate = new Rate();
            rate.currency = "KRW";
            rate.year_no = 2026;
            s.persist(rate);
            Line line = new Line();
            line.id = 1L;
            line.code = "a";
            line.ord = s.find(Ord.class, new OrdId(1, 10));
            s.persist(line);
            Note note = new Note();
            note.id = 1L;
            note.ord = line.ord;
            note.rate = rate;
            s.persist(note);
        });
    }

    private void assertViolation(ConstraintKind kind, String name, String sql) {
        ConstraintViolationException e = assertThrows(ConstraintViolationException.class,
                () -> factory.inTransaction(s -> s.createNativeMutationQuery(sql).executeUpdate()));
        assertEquals(kind, e.getKind(), sql);
        assertEquals(name, e.getConstraintName(), e.getSQLException().getMessage());
    }

    private List<String> foreignKeys() throws SQLException {
        List<String> keys = new ArrayList<>();
        try (Connection con = TestDb.connect(url)) {
            for (String table : List.of("line", "note")) {
                try (ResultSet rs = con.getMetaData().getImportedKeys(null, null, table)) {
                    while (rs.next()) {
                        keys.add(String.join("|", rs.getString("FK_NAME"), rs.getString("FKTABLE_NAME"), rs.getString("FKCOLUMN_NAME"),
                                rs.getString("PKCOLUMN_NAME"), rs.getString("KEY_SEQ")));
                    }
                }
            }
        }
        Collections.sort(keys);
        return keys;
    }

    private SessionFactory factory(String schemaAction) {
        Configuration cfg = new Configuration();
        for (Class<?> entity : List.of(Ord.class, Line.class, Note.class, Rate.class)) {
            cfg.addAnnotatedClass(entity);
        }
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", schemaAction);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        return cfg.buildSessionFactory();
    }
}

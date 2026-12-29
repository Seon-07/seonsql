package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Lob;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.cfg.Configuration;
import org.hibernate.type.SqlTypes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entities with LocalTime, byte[], Lob and binary UUID attributes, and the schema tools of Hibernate on their tables. */
@Timeout(120)
class TimeAndBinaryMappingTest {
    @Entity(name = "Shift")
    @Table(name = "shift")
    static class Shift {
        @Id
        Long id;
        @Column(name = "start_at")
        LocalTime startAt;
        @Column(name = "exact_at", columnDefinition = "time(3)")
        LocalTime exactAt;
        @Column(name = "sql_at")
        Time sqlAt;
    }

    @Entity(name = "Asset")
    @Table(name = "asset")
    static class Asset {
        @Id
        @JdbcTypeCode(SqlTypes.BINARY)
        UUID id;
        @Column(columnDefinition = "binary(16)")
        UUID code;
        byte[] hash;
        @Column(length = 1000)
        byte[] preview;
        @Lob
        byte[] content;
        @ManyToOne
        @JoinColumn(name = "parent_id")
        Asset parent;
    }

    private String url;
    private SessionFactory factory;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl();
        factory = open("create");
    }

    @AfterEach
    void tearDown() throws SQLException {
        factory.close();
        TestDb.closeDatabase(url);
    }

    private SessionFactory open(String ddl) {
        Configuration cfg = new Configuration();
        cfg.addAnnotatedClass(Shift.class).addAnnotatedClass(Asset.class);
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", ddl);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        return cfg.buildSessionFactory();
    }

    private void shift(long id, String at) {
        factory.inTransaction(s -> {
            Shift shift = new Shift();
            shift.id = id;
            shift.startAt = at == null ? null : LocalTime.parse(at);
            shift.exactAt = shift.startAt;
            shift.sqlAt = at == null ? null : Time.valueOf(LocalTime.parse(at));
            s.persist(shift);
        });
    }

    private <T> List<T> list(String hql, Class<T> type, Object... params) {
        return factory.fromSession(s -> {
            var query = s.createSelectionQuery(hql, type);
            for (int i = 0; i < params.length; i++) {
                query.setParameter(i + 1, params[i]);
            }
            return query.getResultList();
        });
    }

    @Test
    @DisplayName("LocalTime is stored, read, compared, ordered and calculated with, to the digits of its column")
    void localTime() {
        // given
        shift(1, "09:30:15.567");
        shift(2, "18:00");
        shift(3, "00:00");
        shift(4, null);

        // when, then
        Shift first = list("from Shift where id = 1", Shift.class).get(0);
        assertEquals(LocalTime.parse("09:30:16"), first.startAt);
        assertEquals(LocalTime.parse("09:30:15.567"), first.exactAt);
        assertEquals(Time.valueOf("09:30:15"), first.sqlAt);
        assertNull(list("from Shift where startAt is null", Shift.class).get(0).exactAt);

        assertEquals(List.of(1L), list("select id from Shift where exactAt = ?1", Long.class, LocalTime.parse("09:30:15.567")));
        assertEquals(List.of(1L), list("select id from Shift where startAt between ?1 and ?2", Long.class,
                LocalTime.of(9, 0), LocalTime.of(17, 0)));
        assertEquals(List.of(3L, 1L), list("select id from Shift where startAt < time 18:00:00 order by startAt", Long.class));
        assertEquals(List.of(2L, 1L, 3L), list("select id from Shift where startAt is not null order by exactAt desc", Long.class));
        assertEquals(List.of(LocalTime.of(18, 0)), list("select max(startAt) from Shift", LocalTime.class));

        assertEquals(List.of(9), list("select extract(hour from startAt) from Shift where id = 1", Integer.class));
        assertEquals(List.of(30), list("select minute(startAt) from Shift where id = 1", Integer.class));
        assertEquals(List.of(15.567f), list("select extract(second from exactAt) from Shift where id = 1", Float.class));
        assertEquals(List.of(2L), list("select id from Shift where hour(startAt) = 18", Long.class));
        assertEquals(List.of(LocalTime.of(1, 0)), list("select startAt + 7 hour from Shift where id = 2", LocalTime.class));
        assertEquals(List.of(Duration.parse("PT8H29M44S")),
                list("select a.startAt - b.startAt from Shift a, Shift b where a.id = 2 and b.id = 1", Duration.class));
        assertEquals(List.of("18:00"), list("select format(startAt as 'HH:mm') from Shift where id = 2", String.class));
        assertNotNull(list("select local time from Shift where id = 1", LocalTime.class).get(0));
        assertEquals(List.of(4L), list("select count(*) from Shift where local time is not null", Long.class));
    }

    @Test
    @DisplayName("byte[], Lob byte[] and binary(16) UUIDs are stored, read, compared and joined")
    void binary() {
        // given
        UUID parentId = new UUID(-1, 7);
        UUID childId = new UUID(1, 7);
        byte[] big = new byte[1_000_000];
        big[999_999] = 5;
        factory.inTransaction(s -> {
            Asset parent = new Asset();
            parent.id = parentId;
            parent.code = new UUID(3, 3);
            parent.hash = new byte[16];
            parent.preview = new byte[1000];
            parent.content = big;
            s.persist(parent);
            Asset child = new Asset();
            child.id = childId;
            child.hash = new byte[0];
            child.parent = parent;
            s.persist(child);
        });

        // when, then
        factory.inTransaction(s -> {
            Asset child = s.find(Asset.class, childId);
            assertEquals(parentId, child.parent.id);
            assertEquals(new UUID(3, 3), child.parent.code);
            assertArrayEquals(new byte[16], child.parent.hash);
            assertArrayEquals(new byte[1000], child.parent.preview);
            assertArrayEquals(big, child.parent.content);
            assertArrayEquals(new byte[0], child.hash);
            assertNull(child.content);
            child.hash = new byte[] {1, 2, 3};
        });
        assertEquals(List.of(childId), list("select id from Asset where hash = ?1", UUID.class, (Object) new byte[] {1, 2, 3}));
        assertEquals(List.of(childId), list("select a.id from Asset a join a.parent p where p.id = ?1", UUID.class, parentId));
        assertEquals(List.of(childId), list("select id from Asset where parent.code = ?1", UUID.class, new UUID(3, 3)));
        assertEquals(List.of(childId, parentId), list("select id from Asset where id in (?1, ?2) order by id", UUID.class, parentId, childId));
        factory.inTransaction(s -> assertEquals(1,
                s.createMutationQuery("delete from Asset where id = ?1").setParameter(1, childId).executeUpdate()));
    }

    /** @return name, type, size and digits of every column */
    private List<String> columns() throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection conn = TestDb.connect(url); ResultSet rs = conn.getMetaData().getColumns(null, null, "%", "%")) {
            while (rs.next()) {
                columns.add(rs.getString("COLUMN_NAME") + " " + rs.getString("TYPE_NAME") + " " + rs.getInt("COLUMN_SIZE") + " "
                        + rs.getInt("DECIMAL_DIGITS"));
            }
        }
        return columns;
    }

    @Test
    @DisplayName("validate accepts the tables that create made, and update sends no statement for them")
    void validateAndUpdate() throws SQLException {
        // given
        List<String> created = columns();
        assertTrue(created.containsAll(List.of("id BINARY 16 0", "hash VARBINARY 255 0", "content BLOB 65535 0", "exact_at TIME 12 3", "start_at TIME 8 0")),
                created.toString());

        // when, then
        open("validate").close();
        for (int time = 0; time < 2; time++) {
            open("update").close();
            assertEquals(created, columns());
        }
    }

    @Test
    @DisplayName("update turns the VARCHAR columns that 3.1.0 made for bytes into BINARY with the same bytes, then validate passes")
    void updateOfTextColumns() throws SQLException {
        // given
        UUID id = new UUID(1, 7);
        factory.close();
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE asset");
            st.execute("CREATE TABLE asset (id VARCHAR(255) NOT NULL, code VARCHAR(255), hash VARCHAR(255), preview VARCHAR(1000), "
                    + "content VARCHAR, parent_id VARCHAR(255), PRIMARY KEY (id), FOREIGN KEY (parent_id) REFERENCES asset (id))");
            st.execute("INSERT INTO asset VALUES ('" + id + "', '" + id + "', 'AQID', '', '" + "QUJD".repeat(3000) + "', '" + id + "')");
        }

        // when
        open("update").close();
        factory = open("validate");

        // then
        factory.inTransaction(s -> {
            Asset asset = s.find(Asset.class, id);
            assertEquals(id, asset.code);
            assertEquals(asset, asset.parent);
            assertArrayEquals(new byte[] {1, 2, 3}, asset.hash);
            assertArrayEquals("ABC".repeat(3000).getBytes(), asset.content);
        });
        assertTrue(columns().contains("parent_id BINARY 16 0"));
    }
}

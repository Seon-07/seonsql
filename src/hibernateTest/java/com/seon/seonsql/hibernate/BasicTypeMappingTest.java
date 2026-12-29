package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.Temporal;
import jakarta.persistence.TemporalType;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Nationalized;
import org.hibernate.cfg.Configuration;
import org.hibernate.tool.schema.Action;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.hibernate.type.NumericBooleanConverter;
import org.hibernate.type.SqlTypes;
import org.hibernate.type.YesNoConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.ZonedDateTime;
import java.util.Currency;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The schema tools of Hibernate on columns of common Java types; UuidMappingTest and TimeAndBinaryMappingTest have the others. */
@Timeout(120)
class BasicTypeMappingTest {
    enum Kind { A, B }

    @Entity(name = "Sample")
    @Table(name = "sample")
    static class Sample {
        @Id
        Long id;
        boolean primitiveFlag;
        Boolean flag;
        @Convert(converter = YesNoConverter.class)
        Boolean yesNo;
        @Convert(converter = NumericBooleanConverter.class)
        Boolean zeroOne;
        Byte tiny;
        Short small;
        int primitiveCount;
        Integer count;
        Long total;
        Float ratio;
        Double rate;
        BigDecimal amount;
        @Column(precision = 12, scale = 4)
        BigDecimal exactAmount;
        BigInteger big;
        Character letter;
        String name;
        @Column(length = 2000)
        String longer;
        @Column(length = 2_000_000_000)
        String longest;
        @Column(columnDefinition = "text")
        String text;
        @Lob
        String body;
        @Lob
        @Column(length = 1000)
        String shortBody;
        @Nationalized
        String national;
        @Lob
        @Nationalized
        String nationalBody;
        @JdbcTypeCode(SqlTypes.LONG32VARCHAR)
        String document;
        @JdbcTypeCode(SqlTypes.CHAR)
        @Column(length = 3)
        String code;
        @JdbcTypeCode(SqlTypes.CHAR)
        UUID charId;
        @Enumerated(EnumType.STRING)
        Kind kind;
        @Enumerated(EnumType.STRING)
        @JdbcTypeCode(SqlTypes.VARCHAR)
        @Column(length = 20)
        Kind varcharKind;
        @Enumerated(EnumType.ORDINAL)
        Kind ordinalKind;
        LocalDate day;
        LocalDateTime at;
        @Column(precision = 3)
        LocalDateTime atMillis;
        Instant instant;
        OffsetDateTime offset;
        ZonedDateTime zoned;
        Date date;
        @Temporal(TemporalType.DATE)
        Date dateOnly;
        Duration duration;
        Year madeIn;
        Currency currency;
        Locale locale;
    }

    @Entity(name = "Memo")
    @Table(name = "memo")
    static class Memo {
        @Id
        Long id;
        @Lob
        String body;
        Character grade;
        @Convert(converter = YesNoConverter.class)
        Boolean open;
    }

    @Entity(name = "Plain")
    @Table(name = "plain")
    static class Plain {
        @Id
        Long id;
        String v;
    }

    private String url;

    @BeforeEach
    void setUp() {
        url = TestDb.uniqueMemUrl();
    }

    @AfterEach
    void tearDown() throws SQLException {
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("validate accepts the table that create made of 42 attributes, and update has nothing to change")
    void ownTable() {
        // given
        try (SessionFactory factory = open(Sample.class, "create", null)) {
            factory.inTransaction(s -> {
                Sample sample = new Sample();
                sample.id = 1L;
                sample.yesNo = true;
                sample.letter = 'x';
                sample.body = "\uAC00".repeat(70_000);
                sample.code = "a";
                sample.charId = new UUID(1, 2);
                sample.kind = Kind.B;
                s.persist(sample);
            });
        }

        // when, then
        open(Sample.class, "validate", null).close();
        assertEquals(List.of(), updates(Sample.class));
        open(Sample.class, "update", null).close();
        try (SessionFactory factory = open(Sample.class, "validate", null)) {
            Sample read = factory.fromSession(s -> s.createSelectionQuery(
                    "from Sample where letter = 'x' and code = 'a' and kind = B and yesNo", Sample.class).getSingleResult());
            assertEquals("\uAC00".repeat(70_000), read.body);
            assertEquals(new UUID(1, 2), read.charId);
        }
    }

    @Test
    @DisplayName("Columns that 3.1.0 named VARCHAR get one ALTER each and keep their values")
    void columnsOfEarlierVersion() throws SQLException {
        // given
        execute("CREATE TABLE memo (id BIGINT PRIMARY KEY, body VARCHAR, grade VARCHAR(1), open VARCHAR(1))",
                "INSERT INTO memo VALUES (1, 'long text', 'A', 'Y')");
        SchemaManagementException e = assertThrows(SchemaManagementException.class, () -> open(Memo.class, "validate", null));
        assertTrue(e.getMessage().contains("found [varchar"), e.getMessage());

        // when
        assertEquals(3, updates(Memo.class).size());
        open(Memo.class, "update", null).close();

        // then
        assertEquals(List.of(), updates(Memo.class));
        try (SessionFactory factory = open(Memo.class, "validate", null)) {
            Memo memo = factory.fromSession(s -> s.find(Memo.class, 1L));
            assertEquals("long text A true", memo.body + " " + memo.grade + " " + memo.open);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"clob", "text", "char(3)", "varchar(20)", "enum ('A','B')"})
    @DisplayName("validate accepts a String attribute on a column of any declared name, as it did in 3.1.0")
    void plainString(String declared) throws SQLException {
        execute("CREATE TABLE plain (id BIGINT PRIMARY KEY, v " + declared + ")");
        open(Plain.class, "validate", null).close();
    }

    private void execute(String... statements) throws SQLException {
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    private SessionFactory open(Class<?> entity, String ddl, StringWriter script) {
        Configuration cfg = new Configuration().addAnnotatedClass(entity);
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", ddl);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        if (script != null) {
            cfg.getProperties().put("jakarta.persistence.schema-generation.scripts.action", Action.UPDATE);
            cfg.getProperties().put("jakarta.persistence.schema-generation.scripts.create-target", script);
        }
        return cfg.buildSessionFactory();
    }

    /** @return the statements that ddl-auto=update would send */
    private List<String> updates(Class<?> entity) {
        StringWriter script = new StringWriter();
        open(entity, "none", script).close();
        return script.toString().lines().filter(line -> !line.isBlank()).toList();
    }
}

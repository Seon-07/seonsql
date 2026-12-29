package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** update and validate find the tables of names with upper case letters, whoever made them. */
@Timeout(120)
class HibernateNameCaseTest {
    private static final List<String> TABLES = List.of(
            "create table OrderGroup (id bigint not null, groupName varchar(255), primary key (id))",
            """
                    create table OrderItem (id bigint not null, itemName varchar(40), itemCode varchar(255), orderGroup_id bigint,
                        primary key (id), constraint UQ_itemCode unique (itemCode),
                        constraint FK_orderGroup foreign key (orderGroup_id) references OrderGroup)""",
            "create index IX_itemName on OrderItem (itemName)");

    @Entity(name = "OrderGroup")
    @Table(name = "OrderGroup")
    static class OrderGroup {
        @Id
        Long id;
        String groupName;
    }

    @Entity(name = "OrderItem")
    @Table(name = "OrderItem", indexes = @Index(name = "IX_itemName", columnList = "itemName"),
            uniqueConstraints = @UniqueConstraint(name = "UQ_itemCode", columnNames = "itemCode"))
    static class OrderItem {
        @Id
        Long id;
        @Column(length = 40)
        String itemName;
        String itemCode;
        @ManyToOne(fetch = FetchType.LAZY)
        OrderGroup orderGroup;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"plain", "quoted", "spring", "lower", "upper"})
    void updateAndValidate(String kind) throws SQLException {
        // given
        String url = TestDb.uniqueMemUrl();
        try (Connection con = TestDb.connect(url); Statement st = con.createStatement()) {
            if (kind.equals("lower") || kind.equals("upper")) {
                for (String sql : TABLES) {
                    st.execute(kind.equals("lower") ? sql.toLowerCase() : sql.toUpperCase());
                }
            } else {
                factory(url, "create", kind).close();
            }
            List<String> made = schema(con.getMetaData());

            // when
            factory(url, "update", kind).close();
            factory(url, "validate", kind).close();

            // then
            assertEquals(13, made.size(), made.toString());
            assertEquals(made, schema(con.getMetaData()));
            try (SessionFactory factory = factory(url, "none", kind)) {
                factory.inTransaction(s -> {
                    OrderItem item = new OrderItem();
                    item.id = 1L;
                    item.itemName = "pen";
                    s.persist(item);
                });
                assertEquals("pen", factory.fromSession(s -> s.find(OrderItem.class, 1L).itemName));
            }
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    private static SessionFactory factory(String url, String action, String kind) {
        Configuration cfg = new Configuration().addAnnotatedClass(OrderGroup.class).addAnnotatedClass(OrderItem.class);
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.hbm2ddl.auto", action);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        cfg.setProperty("hibernate.globally_quoted_identifiers", String.valueOf(kind.equals("quoted")));
        if (kind.equals("spring")) {
            cfg.setProperty("hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.PhysicalNamingStrategySnakeCaseImpl");
        }
        return cfg.buildSessionFactory();
    }

    /** @return each table, column, index and foreign key, so that whatever update adds makes it longer */
    private static List<String> schema(DatabaseMetaData md) throws SQLException {
        List<String> found = new ArrayList<>();
        try (ResultSet tables = md.getTables(null, null, "%", null)) {
            while (tables.next()) {
                String table = tables.getString("TABLE_NAME");
                found.add(table);
                try (ResultSet columns = md.getColumns(null, null, table, "%");
                     ResultSet indexes = md.getIndexInfo(null, null, table, false, true);
                     ResultSet keys = md.getImportedKeys(null, null, table)) {
                    while (columns.next()) {
                        found.add(table + "." + columns.getString("COLUMN_NAME"));
                    }
                    while (indexes.next()) {
                        found.add(table + " index " + indexes.getString("INDEX_NAME"));
                    }
                    while (keys.next()) {
                        found.add(table + " key " + keys.getString("FK_NAME"));
                    }
                }
            }
        }
        return found;
    }
}

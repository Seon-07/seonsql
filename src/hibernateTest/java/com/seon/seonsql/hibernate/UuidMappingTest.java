package com.seon.seonsql.hibernate;

import com.seon.seonsql.support.TestDb;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.hibernate.tool.schema.Action;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The schema tools of Hibernate on UUID columns, for the default mapping and for the one the README told 3.1.0 users to set. */
@Timeout(120)
class UuidMappingTest {
    private static final UUID PARENT = new UUID(1, 7);
    private static final UUID CHILD = new UUID(-1, 7);

    @Entity(name = "Node")
    @Table(name = "node")
    static class Node {
        @Id
        UUID id;
        UUID code;
        @ManyToOne
        Node parent;
    }

    /** VARCHAR without a length is what 3.1.0 made of uuid. */
    @ParameterizedTest(name = "{0} opened with {1}: validate {2}, update sends {3}")
    @CsvSource({"UUID, UUID, true, 0", "UUID, VARCHAR, true, 0", "VARCHAR(36), UUID, false, 3", "VARCHAR(36), VARCHAR, true, 0",
            "VARCHAR, UUID, false, 3", "VARCHAR, VARCHAR, true, 3"})
    @DisplayName("validate and update of columns made with either type")
    void schemaTools(String columnType, String mapping, boolean isValid, int alters, @TempDir Path dir) throws SQLException {
        // given
        String url = TestDb.fileUrl(dir, "db");
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE node (id " + columnType + " NOT NULL, code " + columnType + ", parent_id " + columnType
                    + ", PRIMARY KEY (id), FOREIGN KEY (parent_id) REFERENCES node (id))");
            st.execute("INSERT INTO node VALUES ('" + PARENT + "', NULL, NULL), ('" + CHILD + "', '" + PARENT + "', '" + PARENT + "')");
        }

        try {
            // when, then
            assertEquals(isValid, isValid(url, mapping));
            assertEquals(alters, updates(url, mapping).size());
            open(url, mapping, "update", null).close();
            TestDb.closeDatabase(url);
            assertEquals(List.of(), updates(url, mapping));
            assertTrue(isValid(url, mapping));
            try (SessionFactory factory = open(url, mapping, "none", null)) {
                factory.inSession(s -> {
                    assertEquals(PARENT, s.find(Node.class, CHILD).code);
                    assertEquals(List.of(CHILD), s.createSelectionQuery("select n.id from Node n join n.parent p where p.id = ?1",
                            UUID.class).setParameter(1, PARENT).getResultList());
                });
            }
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    private static SessionFactory open(String url, String mapping, String ddl, StringWriter script) {
        Configuration cfg = new Configuration().addAnnotatedClass(Node.class);
        cfg.setProperty("hibernate.connection.driver_class", "com.seon.seonsql.jdbc.SeonDriver");
        cfg.setProperty("hibernate.connection.url", url + ";mode=h2");
        cfg.setProperty("hibernate.connection.username", "test");
        cfg.setProperty("hibernate.connection.password", TestDb.license());
        cfg.setProperty("hibernate.type.preferred_uuid_jdbc_type", mapping);
        cfg.setProperty("hibernate.hbm2ddl.auto", ddl);
        cfg.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        if (script != null) {
            cfg.getProperties().put("jakarta.persistence.schema-generation.scripts.action", Action.UPDATE);
            cfg.getProperties().put("jakarta.persistence.schema-generation.scripts.create-target", script);
        }
        return cfg.buildSessionFactory();
    }

    private static boolean isValid(String url, String mapping) {
        try {
            open(url, mapping, "validate", null).close();
            return true;
        } catch (SchemaManagementException e) {
            assertTrue(e.getMessage().contains("found [varchar"), e.getMessage());
            return false;
        }
    }

    /** @return the statements that ddl-auto=update would send */
    private static List<String> updates(String url, String mapping) {
        StringWriter script = new StringWriter();
        open(url, mapping, "none", script).close();
        return script.toString().lines().filter(line -> !line.isBlank()).toList();
    }
}

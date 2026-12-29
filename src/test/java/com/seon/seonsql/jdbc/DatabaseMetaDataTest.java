package com.seon.seonsql.jdbc;

import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseMetaDataTest {
    private String url;
    private Connection conn;
    private Statement st;
    private DatabaseMetaData md;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        md = conn.getMetaData();
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    /** One "a|b|c" string per row for the given labels. */
    private static List<String> rows(ResultSet rs, String... labels) throws SQLException {
        try (rs) {
            List<String> result = new ArrayList<>();
            while (rs.next()) {
                List<String> cells = new ArrayList<>();
                for (String label : labels) {
                    cells.add(rs.getString(label));
                }
                result.add(String.join("|", cells));
            }
            return result;
        }
    }

    private Connection connectAgain(boolean isRemote) throws SQLException {
        if (!isRemote) {
            return TestDb.connect(url);
        }
        TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests").close();
        return DriverManager.getConnection("jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/"
                + url.substring(url.lastIndexOf(':') + 1), "anyone", "secret-for-tests");
    }

    /** Everything Hibernate reads before it decides on its DDL. */
    private static List<String> schema(DatabaseMetaData md) throws SQLException {
        List<String> result = new ArrayList<>();
        for (String table : rows(md.getTables(null, null, "%", null), "TABLE_NAME")) {
            result.add(table);
            result.addAll(rows(md.getColumns(null, null, table, "%"), "TABLE_NAME", "COLUMN_NAME", "ORDINAL_POSITION"));
            result.addAll(rows(md.getPrimaryKeys(null, null, table), "TABLE_NAME", "PK_NAME", "COLUMN_NAME"));
            result.addAll(rows(md.getIndexInfo(null, null, table, false, true), "TABLE_NAME", "INDEX_NAME", "COLUMN_NAME"));
            result.addAll(rows(md.getImportedKeys(null, null, table), "FKTABLE_NAME", "FK_NAME", "PKTABLE_NAME"));
        }
        return result;
    }

    private static List<String> labels(ResultSet rs) throws SQLException {
        try (rs) {
            assertFalse(rs.next());
            ResultSetMetaData meta = rs.getMetaData();
            List<String> result = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                result.add(meta.getColumnLabel(i));
            }
            return result;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    @DisplayName("Uncommitted DDL of another connection neither shows in the metadata nor blocks it")
    void uncommittedDdlIsInvisible(boolean isRemote) throws SQLException {
        // given
        st.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE child (id INT PRIMARY KEY, parent_id INT)");
        st.execute("CREATE TABLE gone (id INT PRIMARY KEY)");
        List<String> changes = List.of("CREATE TABLE fresh (id INT)", "ALTER TABLE child ADD COLUMN note VARCHAR(10)",
                "CREATE INDEX idx_child ON child (parent_id)",
                "ALTER TABLE child ADD CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id)",
                "DROP TABLE gone");
        List<String> before = schema(md);
        try (Connection other = connectAgain(isRemote); Statement ddl = other.createStatement()) {
            other.setAutoCommit(false);

            // when
            for (String change : changes) {
                ddl.execute(change);
            }
            List<String> during = schema(md);
            List<String> own = schema(other.getMetaData());
            other.rollback();
            List<String> afterRollback = schema(other.getMetaData());
            for (String change : changes) {
                ddl.execute(change);
            }
            other.commit();

            // then
            assertEquals(before, during);
            assertEquals(before, afterRollback);
            assertFalse(own.contains("gone"));
            assertTrue(own.containsAll(List.of("fresh", "child|note|3", "child|idx_child|parent_id", "child|fk_child|parent")),
                    own.toString());
            assertEquals(own, schema(md));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, true", "false, false", "true, true", "true, false"})
    @Timeout(20)
    @DisplayName("DDL and metadata reads alternate on one connection, and each read sees the DDL before it")
    void ddlAndMetadataAlternate(boolean isRemote, boolean isAutoCommit) throws SQLException {
        // given
        List<String> seen = new ArrayList<>();
        try (Connection other = connectAgain(isRemote); Statement ddl = other.createStatement()) {
            other.setAutoCommit(isAutoCommit);
            DatabaseMetaData own = other.getMetaData();

            // when
            ddl.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
            seen.addAll(rows(own.getTables(null, null, "parent", null), "TABLE_NAME"));
            ddl.execute("CREATE TABLE child (id INT PRIMARY KEY, parent_id INT)");
            seen.addAll(rows(own.getPrimaryKeys(null, null, "child"), "COLUMN_NAME"));
            ddl.execute("ALTER TABLE child ADD COLUMN note VARCHAR(10)");
            seen.addAll(rows(own.getColumns(null, null, "child", "note"), "COLUMN_NAME"));
            ddl.execute("CREATE INDEX idx_child ON child (parent_id)");
            seen.addAll(rows(own.getIndexInfo(null, null, "child", false, true), "INDEX_NAME"));
            ddl.execute("ALTER TABLE child ADD CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent (id)");
            seen.addAll(rows(own.getImportedKeys(null, null, "child"), "FK_NAME"));
            other.commit();
        }

        // then
        assertEquals(List.of("parent", "id", "note", "__pk", "idx_child", "fk_child"), seen);
        assertEquals(List.of("fk_child"), rows(md.getExportedKeys(null, null, "parent"), "FK_NAME"));
    }

    @Test
    @Timeout(30)
    @DisplayName("Metadata reads do not fail while another connection changes the same table")
    void metadataBesideDdl() throws Exception {
        // given
        StringBuilder columns = new StringBuilder("id INT PRIMARY KEY");
        for (int i = 0; i < 60; i++) {
            columns.append(", c").append(i).append(" INT");
        }
        st.execute("CREATE TABLE t (" + columns + ")");
        AtomicBoolean isStopped = new AtomicBoolean();
        CompletableFuture<Void> changes = CompletableFuture.runAsync(() -> {
            try (Connection other = TestDb.connect(url); Statement ddl = other.createStatement()) {
                while (!isStopped.get()) {
                    ddl.execute("ALTER TABLE t ADD COLUMN extra INT");
                    ddl.execute("ALTER TABLE t DROP COLUMN extra");
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        // when
        Set<Integer> columnCounts = new TreeSet<>();
        try {
            long deadline = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() - deadline < 0) {
                columnCounts.add(rows(md.getColumns(null, null, "t", "%"), "COLUMN_NAME").size());
                assertEquals(List.of("__pk"), rows(md.getIndexInfo(null, null, "t", false, true), "INDEX_NAME"));
            }
        } finally {
            isStopped.set(true);
            changes.get(10, TimeUnit.SECONDS);
        }

        // then
        assertEquals(Set.of(61, 62), columnCounts);
    }

    @Test
    @DisplayName("name patterns honour the search string escape and treat every other character as a literal")
    void namePatterns() throws SQLException {
        // given
        st.execute("CREATE TABLE user_role (id INT PRIMARY KEY, role_name VARCHAR(20), rolexname VARCHAR(20))");
        st.execute("CREATE TABLE userxrole (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE \"a+b(c)\" (id INT PRIMARY KEY)");
        String escaped = "user" + md.getSearchStringEscape() + "_role";

        // when / then
        assertEquals(List.of("user_role"), rows(md.getTables(null, null, escaped, null), "TABLE_NAME"));
        assertEquals(List.of("user_role"), rows(md.getTables(null, null, escaped.toUpperCase(), null), "TABLE_NAME"));
        assertEquals(2, rows(md.getTables(null, null, "user_role", null), "TABLE_NAME").size());
        assertEquals(List.of("a+b(c)"), rows(md.getTables(null, null, "a+b(c)", null), "TABLE_NAME"));
        assertEquals(List.of(), rows(md.getTables(null, null, "a+b(", null), "TABLE_NAME"));
        assertEquals(List.of(), rows(md.getTables(null, null, "user.role", null), "TABLE_NAME"));
        assertEquals(3, rows(md.getTables(null, null, null, new String[]{"VIEW", "TABLE"}), "TABLE_NAME").size());
        assertEquals(List.of(), rows(md.getTables(null, null, "%", new String[]{"VIEW"}), "TABLE_NAME"));
        assertEquals(List.of("role_name"), rows(md.getColumns(null, null, escaped, "role\\_%"), "COLUMN_NAME"));
    }

    @Test
    @DisplayName("table and column names come in the lower case the driver promises, key names and queries as declared")
    void nameCase() throws SQLException {
        // given
        st.execute("CREATE TABLE \"OrderGroup\" (\"groupNo\" INT PRIMARY KEY, Code INT)");
        st.execute("CREATE TABLE OrderItem (itemNo INT PRIMARY KEY, groupNo INT, CONSTRAINT FK_Group FOREIGN KEY (groupNo) REFERENCES OrderGroup)");
        st.execute("CREATE INDEX IX_Code ON OrderGroup (Code)");

        // when / then
        assertTrue(md.storesLowerCaseIdentifiers() && md.storesLowerCaseQuotedIdentifiers());
        assertFalse(md.supportsMixedCaseIdentifiers() || md.supportsMixedCaseQuotedIdentifiers() || md.storesMixedCaseQuotedIdentifiers());
        for (String table : List.of("ordergroup", "OrderGroup", "ORDERGROUP")) {
            assertEquals(List.of("ordergroup"), rows(md.getTables(null, null, table, null), "TABLE_NAME"));
            assertEquals(List.of("ordergroup|groupno", "ordergroup|code"), rows(md.getColumns(null, null, table, "%"), "TABLE_NAME", "COLUMN_NAME"));
            assertEquals(List.of("ordergroup|groupno|PK_OrderGroup"), rows(md.getPrimaryKeys(null, null, table), "TABLE_NAME", "COLUMN_NAME", "PK_NAME"));
            assertEquals(List.of("ordergroup|groupno|__pk", "ordergroup|code|IX_Code"),
                    rows(md.getIndexInfo(null, null, table, false, true), "TABLE_NAME", "COLUMN_NAME", "INDEX_NAME"));
            assertEquals(List.of("groupno"), rows(md.getBestRowIdentifier(null, null, table, DatabaseMetaData.bestRowSession, true), "COLUMN_NAME"));
        }
        String[] labels = {"PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "FK_NAME"};
        List<String> keys = List.of("ordergroup|groupno|orderitem|groupno|FK_Group");
        assertEquals(keys, rows(md.getImportedKeys(null, null, "OrderItem"), labels));
        assertEquals(keys, rows(md.getExportedKeys(null, null, "OrderGroup"), labels));
        assertEquals(keys, rows(md.getCrossReference(null, null, "OrderGroup", null, null, "OrderItem"), labels));
        try (ResultSet rs = st.executeQuery("SELECT * FROM OrderGroup")) {
            assertEquals("groupNo", rs.getMetaData().getColumnName(1));
            assertEquals("OrderGroup", rs.getMetaData().getTableName(1));
        }
    }

    @Test
    @DisplayName("imported keys are separate one-column keys and PK_NAME is the index name of a referenced UNIQUE key")
    void importedKeys() throws SQLException {
        // given
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, code INT UNIQUE, ext INT, CONSTRAINT uq_ext UNIQUE (ext))");
        st.execute("CREATE TABLE c (a INT REFERENCES p (id), b INT REFERENCES p (code), CONSTRAINT fk_ext FOREIGN KEY (a) REFERENCES p (ext))");

        // when
        List<String> keys = rows(md.getImportedKeys(null, null, "c"), "FK_NAME", "PKCOLUMN_NAME", "KEY_SEQ", "PK_NAME");

        // then
        Collections.sort(keys);
        assertEquals(List.of("FK_c_a|id|1|PK_p", "FK_c_b|code|1|__uq_code", "fk_ext|ext|1|uq_ext"), keys);
        assertEquals(List.of("PK_p"), rows(md.getPrimaryKeys(null, null, "p"), "PK_NAME"));
        assertTrue(rows(md.getIndexInfo(null, null, "p", true, false), "INDEX_NAME").containsAll(List.of("__uq_code", "uq_ext")));
    }

    @Test
    @DisplayName("a composite foreign key has a row per column with its KEY_SEQ, paired as declared")
    void compositeForeignKey() throws SQLException {
        // given
        st.execute("CREATE TABLE child (x INT, y INT, CONSTRAINT fk_late FOREIGN KEY (x, y) REFERENCES p)");
        List<String> beforeParent = rows(md.getImportedKeys(null, null, "child"), "PKCOLUMN_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "PK_NAME");
        st.execute("CREATE TABLE p (a INT, b INT, c INT, PRIMARY KEY (a, b), CONSTRAINT uq_bc UNIQUE (b, c))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (X, Y) REFERENCES p (C, B) ON DELETE CASCADE)");
        String[] labels = {"PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "FK_NAME", "PK_NAME"};

        // when
        List<String> imported = rows(md.getImportedKeys(null, null, "c"), labels);

        // then
        assertEquals(List.of("|x|1|PK_p", "|y|2|PK_p"), beforeParent);
        assertEquals(List.of("p|c|c|x|1|FK_c_x_y|uq_bc", "p|b|c|y|2|FK_c_x_y|uq_bc"), imported);
        assertEquals(imported, rows(md.getCrossReference(null, null, "p", null, null, "c"), labels));
        List<String> exported = new ArrayList<>(imported);
        exported.addAll(List.of("p|a|child|x|1|fk_late|PK_p", "p|b|child|y|2|fk_late|PK_p"));
        assertEquals(exported, rows(md.getExportedKeys(null, null, "p"), labels));
    }

    @Test
    @DisplayName("exported keys and cross references list the foreign keys of every child table in name order")
    void exportedKeysAndCrossReference() throws SQLException {
        // given
        st.execute("CREATE TABLE parent (id INT PRIMARY KEY, up INT REFERENCES parent (id))");
        st.execute("CREATE TABLE other (id INT PRIMARY KEY)");
        st.execute("CREATE TABLE z_child (pid INT, oid INT REFERENCES other (id), "
                + "CONSTRAINT fk_z FOREIGN KEY (pid) REFERENCES PARENT (id) ON DELETE CASCADE)");
        st.execute("CREATE TABLE a_child (pid INT REFERENCES parent (id))");
        String[] labels = {"PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "FK_NAME", "DELETE_RULE"};

        // when / then
        String zRow = "parent|id|z_child|pid|fk_z|" + DatabaseMetaData.importedKeyCascade;
        assertEquals(List.of(
                "parent|id|a_child|pid|FK_a_child_pid|" + DatabaseMetaData.importedKeyNoAction,
                "parent|id|parent|up|FK_parent_up|" + DatabaseMetaData.importedKeyNoAction,
                zRow), rows(md.getExportedKeys(null, null, "parent"), labels));
        assertEquals(List.of(zRow), rows(md.getCrossReference(null, null, "Parent", null, null, "Z_CHILD"), labels));
        assertEquals(List.of(), rows(md.getCrossReference(null, null, "other", null, null, "a_child"), labels));
        assertEquals(14, labels(md.getExportedKeys(null, null, "z_child")).size());
        assertEquals(14, labels(md.getCrossReference(null, null, null, null, null, null)).size());
    }

    @Test
    @DisplayName("a foreign key declared before its parent table resolves to the parent's primary key once that exists")
    void foreignKeyBeforeParent() throws SQLException {
        // given
        st.execute("CREATE TABLE child (pid INT REFERENCES late)");
        assertEquals(List.of("late|PK_late"), rows(md.getImportedKeys(null, null, "child"), "PKTABLE_NAME", "PK_NAME"));

        // when
        st.execute("CREATE TABLE late (id INT PRIMARY KEY)");

        // then
        assertEquals(List.of("late|id|PK_late"),
                rows(md.getImportedKeys(null, null, "child"), "PKTABLE_NAME", "PKCOLUMN_NAME", "PK_NAME"));
    }

    @Test
    @DisplayName("the best row identifier is the primary key; without one only the header comes back")
    void bestRowIdentifier() throws SQLException {
        // given
        st.execute("CREATE TABLE pair (b DECIMAL(12, 3), a VARCHAR(7), v INT, PRIMARY KEY (a, b))");
        st.execute("CREATE TABLE heap (v INT)");

        // when / then
        assertEquals(List.of("2|a|12|VARCHAR|7|1", "2|b|3|DECIMAL|12|1"),
                rows(md.getBestRowIdentifier(null, null, "pair", DatabaseMetaData.bestRowSession, false),
                        "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "PSEUDO_COLUMN"));
        assertEquals(List.of("SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH",
                        "DECIMAL_DIGITS", "PSEUDO_COLUMN"),
                labels(md.getBestRowIdentifier(null, null, "heap", DatabaseMetaData.bestRowTemporary, true)));
    }

    @Test
    @DisplayName("type info has the 18 standard columns and is ordered by DATA_TYPE")
    void typeInfo() throws SQLException {
        // given
        List<Integer> jdbcTypes = new ArrayList<>();
        int columnCount;

        // when
        try (ResultSet rs = md.getTypeInfo()) {
            columnCount = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                jdbcTypes.add(rs.getInt("DATA_TYPE"));
            }
        }

        // then
        assertEquals(18, columnCount);
        assertEquals(List.of(Types.BIGINT, Types.VARBINARY, Types.DECIMAL, Types.INTEGER, Types.DOUBLE, Types.VARCHAR, Types.BOOLEAN,
                Types.DATE, Types.TIME, Types.TIMESTAMP), jdbcTypes);
        assertTrue(rows(md.getTypeInfo(), "TYPE_NAME", "LITERAL_PREFIX", "CREATE_PARAMS", "NUM_PREC_RADIX")
                .containsAll(List.of("DECIMAL|null|precision,scale|10", "VARCHAR|'|length|null", "DATE|'|null|null")));
    }

    @Test
    @DisplayName("getSchemas applies the schema pattern")
    void schemaPattern() throws SQLException {
        assertEquals(List.of("PUBLIC"), rows(md.getSchemas(), "TABLE_SCHEM"));
        assertEquals(List.of("PUBLIC"), rows(md.getSchemas(null, "pub%"), "TABLE_SCHEM"));
        assertEquals(List.of("PUBLIC"), rows(md.getSchemas("PUBLIC", null), "TABLE_SCHEM"));
        assertEquals(List.of("TABLE_SCHEM", "TABLE_CATALOG"), labels(md.getSchemas(null, "INFORMATION\\_SCHEMA")));
    }

    @Test
    @DisplayName("getColumns reports DECIMAL precision as the size and no column as generated")
    void columnSizes() throws SQLException {
        // given
        st.execute("CREATE TABLE sized (id INT AUTO_INCREMENT PRIMARY KEY, price DECIMAL(10, 2), free DECIMAL, "
                + "n INT(11), ts TIMESTAMP(6), name VARCHAR(50))");

        // when
        List<String> columns = rows(md.getColumns(null, null, "sized", null),
                "COLUMN_NAME", "COLUMN_SIZE", "DECIMAL_DIGITS", "IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN");

        // then
        assertEquals(List.of("id|10|0|YES|NO", "price|10|2|NO|NO", "free|38|0|NO|NO", "n|10|0|NO|NO", "ts|29|0|NO|NO",
                "name|50|0|NO|NO"), columns);
    }

    @Test
    @DisplayName("results that are always empty still carry the header of the JDBC specification")
    void emptyResultsHaveHeaders() throws SQLException {
        assertEquals(9, labels(md.getProcedures(null, null, "%")).size());
        assertEquals(20, labels(md.getProcedureColumns(null, null, "%", "%")).size());
        assertEquals(6, labels(md.getFunctions(null, null, "%")).size());
        assertEquals(17, labels(md.getFunctionColumns(null, null, "%", "%")).size());
        assertEquals(8, labels(md.getColumnPrivileges(null, null, "t", "%")).size());
        assertEquals(7, labels(md.getTablePrivileges(null, null, "%")).size());
        assertEquals(8, labels(md.getVersionColumns(null, null, "t")).size());
        assertEquals(7, labels(md.getUDTs(null, null, "%", null)).size());
        assertEquals(6, labels(md.getSuperTypes(null, null, "%")).size());
        assertEquals(4, labels(md.getSuperTables(null, null, "%")).size());
        assertEquals(21, labels(md.getAttributes(null, null, "%", "%")).size());
        assertEquals(12, labels(md.getPseudoColumns(null, null, "%", "%")).size());
        assertEquals(List.of("NAME", "MAX_LEN", "DEFAULT_VALUE", "DESCRIPTION"), labels(md.getClientInfoProperties()));
    }

    @Test
    @DisplayName("every catalog read on a closed connection is 08003")
    void closedConnection() throws SQLException {
        // given
        Connection other = TestDb.connect(url);
        DatabaseMetaData closed = other.getMetaData();
        other.close();

        // when / then
        List<Executable> reads = List.of(
                () -> closed.getTables(null, null, "%", null),
                () -> closed.getColumns(null, null, "%", "%"),
                () -> closed.getPrimaryKeys(null, null, "t"),
                () -> closed.getIndexInfo(null, null, "t", false, false),
                () -> closed.getImportedKeys(null, null, "t"),
                () -> closed.getExportedKeys(null, null, "t"),
                () -> closed.getCrossReference(null, null, "t", null, null, "t"),
                () -> closed.getBestRowIdentifier(null, null, "t", DatabaseMetaData.bestRowSession, true));
        for (Executable read : reads) {
            assertEquals("08003", assertThrows(SQLException.class, read).getSQLState());
        }
    }
}

package com.seon.seonsql.jdbc;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.SqlLexer;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.Token;
import com.seon.seonsql.sql.TokenType;
import com.seon.seonsql.sql.ast.Statement.TransactionStmt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** The {@code ;init=} schema script: runs once on an empty database, then pins the database to its checksum. */
final class InitScript {
    static final String HISTORY_TABLE = "SEONSQL_INIT_HISTORY";
    private static final System.Logger LOG = System.getLogger(InitScript.class.getName());

    private InitScript() {
    }

    /**
     * Installs the script on an empty database in one transaction, otherwise checks it against the recorded checksum.
     * @throws SeonSqlException 08001 script missing or unreadable, 55000 checksum mismatch or tables built without it
     */
    static void apply(SeonDatabase db, String location, String url) {
        String script = read(location).replace("\r\n", "\n");
        if (script.startsWith("\uFEFF")) {
            script = script.substring(1);
        }
        String checksum;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(script.getBytes(StandardCharsets.UTF_8));
            checksum = HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }

        try (SeonConnection conn = new SeonConnection(db, url, false)) {
            if (!db.getCatalog().hasTable(HISTORY_TABLE)) {
                install(conn, location, script, checksum);
                return;
            }
            String recorded = null;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT checksum FROM " + HISTORY_TABLE)) {
                if (rs.next()) {
                    recorded = rs.getString(1);
                }
            }
            if (!checksum.equals(recorded)) {
                String recordedPrefix = recorded == null ? "none" : recorded.substring(0, Math.min(12, recorded.length()));
                throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, "Init script " + location
                        + " differs from the one this database was initialized with (recorded checksum " + recordedPrefix
                        + ", current " + checksum.substring(0, 12) + "); restore that script or start from a new database");
            }
        } catch (SQLException e) {
            throw new SeonSqlException(stateOf(e), "Init script " + location + " failed: " + e.getMessage(), e);
        }
    }

    private static void install(SeonConnection conn, String location, String script, String checksum)
            throws SQLException {
        CatalogManager catalog = conn.getDatabase().getCatalog();
        requireEmpty(catalog, 0, location);
        List<String> statements = split(script, location);
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE " + HISTORY_TABLE
                    + " (checksum VARCHAR(64) NOT NULL, script VARCHAR(500) NOT NULL, installed_at TIMESTAMP NOT NULL)");
            // the CREATE holds the writer permit, so no other connection can add a table until the commit
            requireEmpty(catalog, 1, location);
            for (int i = 0; i < statements.size(); i++) {
                String sql = statements.get(i);
                try {
                    if (SqlParser.parse(sql) instanceof TransactionStmt) {
                        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                                "BEGIN, COMMIT, ROLLBACK and SAVEPOINT are not allowed; the whole script runs in one transaction");
                    }
                    st.execute(sql);
                } catch (SQLException | SeonSqlException e) {
                    throw new SeonSqlException(stateOf(e),
                            "Init script " + location + " statement " + (i + 1) + " failed: " + e.getMessage(), e);
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + HISTORY_TABLE
                + " (checksum, script, installed_at) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
            ps.setString(1, checksum);
            ps.setString(2, location);
            ps.executeUpdate();
        }
        conn.commit();
        LOG.log(System.Logger.Level.INFO, "Init script " + location + " installed on " + conn.getDatabase().getKey()
                + " (" + statements.size() + " statements, checksum " + checksum.substring(0, 12) + ")");
    }

    private static void requireEmpty(CatalogManager catalog, int ownTables, String location) {
        if (catalog.getAllTables().size() > ownTables || !catalog.getAllSequences().isEmpty()) {
            throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, "Init script " + location
                    + ": database already has tables or sequences but no " + HISTORY_TABLE
                    + " (created without init); remove the init option or start from an empty database");
        }
    }

    /**
     * Splits on the lexer's semicolons, so a ';' inside a string literal or a '--' comment stays in its statement.
     * @throws SeonSqlException 42000 for a block comment, which the lexer would skip up to the end when unclosed
     */
    private static List<String> split(String script, String location) {
        int line = 1;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            char next = i + 1 < script.length() ? script.charAt(i + 1) : 0;
            if (c == '\n') {
                line++;
            } else if (c == '-' && next == '-') {
                while (i + 1 < script.length() && script.charAt(i + 1) != '\n') {
                    i++;
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                // quoting follows SqlLexer: a doubled quote stays inside the literal or identifier
                int end = i + 1;
                while (end < script.length() && !(script.charAt(end) == c
                        && (end + 1 >= script.length() || script.charAt(end + 1) != c))) {
                    if (script.charAt(end) == '\n') {
                        line++;
                    }
                    end += script.charAt(end) == c ? 2 : 1;
                }
                i = end;
            } else if (c == '/' && next == '*') {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Init script " + location + " line " + line
                        + ": block comments are not supported, use -- comments");
            }
        }

        List<Token> tokens;
        try {
            tokens = new SqlLexer(script).tokenize();
        } catch (SeonSqlException e) {
            throw new SeonSqlException(e.getSqlState(), "Init script " + location + ": " + e.getMessage(), e);
        }
        List<String> statements = new ArrayList<>();
        int start = 0;
        boolean hasContent = false;
        for (Token token : tokens) {
            if (token.type() != TokenType.SEMICOLON && token.type() != TokenType.EOF) {
                hasContent = true;
                continue;
            }
            if (hasContent) {
                statements.add(script.substring(start, token.position()).strip());
            }
            start = token.position() + 1;
            hasContent = false;
        }
        return statements;
    }

    private static String read(String location) {
        try {
            if (location.isBlank()) {
                throw new NoSuchFileException("(empty)");
            }
            if (location.startsWith("classpath:")) {
                String resource = location.substring("classpath:".length());
                resource = resource.startsWith("/") ? resource.substring(1) : resource;
                ClassLoader context = Thread.currentThread().getContextClassLoader();
                InputStream fromContext = context == null ? null : context.getResourceAsStream(resource);
                InputStream in = fromContext != null ? fromContext
                        : InitScript.class.getClassLoader().getResourceAsStream(resource);
                if (in == null) {
                    throw new NoSuchFileException(resource);
                }
                try (in) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            String path = location.startsWith("file:") ? location.substring("file:".length()) : location;
            return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT, "Init script not found: " + location, e);
        } catch (IOException | InvalidPathException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT,
                    "Cannot read init script " + location + ": " + e.getMessage(), e);
        }
    }

    private static SqlState stateOf(Exception e) {
        if (e instanceof SeonSqlException seon) {
            return seon.getSqlState();
        }
        return e.getCause() instanceof SeonSqlException seon ? seon.getSqlState() : SqlState.INTERNAL_ERROR;
    }
}

package com.seon.seonsql.engine;

import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Statement;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Parsed statements by their SQL, one set for all sessions of a database.
 * @implNote parsing reads nothing but the SQL, and nobody changes a parsed statement, so any number of threads may run one
 */
final class ParsedStatements {
    /** Longer SQL, such as an IN list of thousands, takes much longer to run than to parse. */
    private static final int MAX_LENGTH = 8192;
    /** Of all SQL in here together; a parsed statement takes about 10 bytes for each character. */
    private static final int MAX_TOTAL_LENGTH = 1 << 17;

    private static final class Entry {
        private final Statement statement;
        /** Negative until somebody asks; threads that ask at once find the same number. */
        private int parameterCount = -1;

        private Entry(Statement statement) {
            this.statement = statement;
        }
    }

    private final Map<String, Entry> bySql = new ConcurrentHashMap<>();
    private int totalLength;

    Statement parse(String sql) {
        if (sql.length() > MAX_LENGTH) {
            return SqlParser.parse(sql);
        }
        Entry known = bySql.get(sql);
        if (known != null) {
            return known.statement;
        }
        Statement parsed = SqlParser.parse(sql);
        if (isReusable(sql, parsed)) {
            keep(sql, new Entry(parsed));
        }
        return parsed;
    }

    /** Same as SqlParser.countParameters. */
    int countParameters(String sql) {
        Entry known = sql.length() > MAX_LENGTH ? null : bySql.get(sql);
        if (known == null) {
            return SqlParser.countParameters(sql);
        }
        if (known.parameterCount < 0) {
            known.parameterCount = SqlParser.countParameters(sql);
        }
        return known.parameterCount;
    }

    private synchronized void keep(String sql, Entry entry) {
        if (totalLength + sql.length() > MAX_TOTAL_LENGTH) {
            // the statements in use are back after one more parse each
            bySql.clear();
            totalLength = 0;
        }
        if (bySql.putIfAbsent(sql, entry) == null) {
            totalLength += sql.length();
        }
    }

    /** @return false for DDL, whose parts become part of the catalog, and for SQL that is unlikely to come again */
    private static boolean isReusable(String sql, Statement parsed) {
        boolean isQueryOrDml = parsed instanceof Statement.SelectStmt || parsed instanceof Statement.InsertStmt
                || parsed instanceof Statement.UpdateStmt || parsed instanceof Statement.DeleteStmt || parsed instanceof Statement.MergeStmt;
        return isQueryOrDml && (sql.indexOf('?') >= 0 || !hasLiteral(sql));
    }

    /** @return true when a number or a text is written into sql, most often near its end */
    private static boolean hasLiteral(String sql) {
        for (int i = sql.length() - 1; i >= 0; i--) {
            char c = sql.charAt(i);
            if (c == '\'' || c >= '0' && c <= '9' && (i == 0 || !Character.isJavaIdentifierPart(sql.charAt(i - 1)))) {
                return true;
            }
        }
        return false;
    }
}

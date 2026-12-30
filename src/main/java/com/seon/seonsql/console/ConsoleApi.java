package com.seon.seonsql.console;

import com.seon.seonsql.catalog.CheckConstraint;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.SequenceMetadata;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.engine.EmbeddedSession;
import com.seon.seonsql.engine.QueryExplainer;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.engine.SqlSession;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.BufferPoolManager;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.tx.LockManager;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.TransactionManager;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** REST API operations executed directly against open {@link SeonDatabase} instances. */
final class ConsoleApi {
    private static final long QUERY_TIMEOUT_MS = 30_000L;
    private static final int DEFAULT_MAX_ROWS = 500;
    private static final int HARD_MAX_ROWS = 5_000;
    /** Bytes of a longer BINARY that the page gets; a multiple of 3, so that their Base64 has no padding. */
    private static final int SHOWN_BYTES = 768;

    private ConsoleApi() {
    }

    static Map<String, Object> buildDbSummary(String name, SeonDatabase db, Path basePath) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("mode", db.isInMemory() ? "memory" : "file");
        m.put("key", db.getKey());
        m.put("path", basePath == null ? null : basePath.toString());
        m.put("dbBytes", fileSize(basePath, ".db"));
        m.put("walBytes", fileSize(basePath, ".wal"));
        m.put("catBytes", fileSize(basePath, ".cat"));

        var tables = db.getCatalog().getAllTables();
        int indexCount = 0;
        long totalPages = 0;
        for (TableMetadata meta : tables) {
            indexCount += db.collectEffectiveIndexes(meta).size();
            totalPages += meta.pageCount();
        }
        m.put("tableCount", tables.size());
        m.put("indexCount", indexCount);
        m.put("sequenceCount", db.getCatalog().getAllSequences().size());
        m.put("totalPages", totalPages);
        m.put("pageSize", DiskManager.PAGE_SIZE);
        m.put("indexHits", db.getIndexHitCount());
        m.put("fullScans", db.getFullScanCount());

        BufferPoolManager bp = db.getBufferPool();
        m.put("bufferPoolMaxPages", bp.getPoolSize());
        m.put("bufferPoolCachedPages", bp.getCachedPageCount());
        m.put("poisoned", db.isPoisoned());
        return m;
    }

    static Map<String, Object> buildSchema(SeonDatabase db) {
        List<TableMetadata> allTables = new ArrayList<>(db.getCatalog().getAllTables());
        allTables.sort(Comparator.comparing(TableMetadata::getTableName, String.CASE_INSENSITIVE_ORDER));

        EmbeddedSession session = new EmbeddedSession(db);
        List<Map<String, Object>> tableList = new ArrayList<>(allTables.size());
        long totalRows = 0;
        try {
            for (TableMetadata meta : allTables) {
                long rowCount = countTableRows(session, meta.getTableName());
                if (rowCount > 0) {
                    totalRows += rowCount;
                }
                tableList.add(describeTable(db, meta, rowCount));
            }
        } finally {
            close(session);
        }

        List<SequenceMetadata> allSeqs = new ArrayList<>(db.getCatalog().getAllSequences());
        allSeqs.sort(Comparator.comparing(SequenceMetadata::getName, String.CASE_INSENSITIVE_ORDER));
        List<Map<String, Object>> seqList = new ArrayList<>(allSeqs.size());
        for (SequenceMetadata seq : allSeqs) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("name", seq.getName());
            sm.put("nextValue", seq.currentNextValue());
            sm.put("incrementBy", seq.getIncrementBy());
            seqList.add(sm);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tables", tableList);
        out.put("sequences", seqList);
        out.put("totalRows", totalRows);
        out.put("indexHits", db.getIndexHitCount());
        out.put("fullScans", db.getFullScanCount());
        return out;
    }

    private static Map<String, Object> describeTable(SeonDatabase db, TableMetadata meta, long rowCount) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", meta.getTableName());
        t.put("rowCount", rowCount);
        t.put("pageCount", meta.pageCount());
        t.put("approxBytes", (long) meta.pageCount() * DiskManager.PAGE_SIZE);
        t.put("primaryKey", meta.getPrimaryKeyColumns());

        List<Map<String, Object>> cols = new ArrayList<>(meta.getColumns().size());
        for (ColumnDefinition c : meta.getColumns()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("name", c.getName());
            cm.put("type", formatColumnType(c));
            cm.put("baseType", c.getType().name());
            cm.put("nullable", c.isNullable());
            cm.put("primaryKey", c.isPrimaryKey());
            cm.put("autoIncrement", c.isAutoIncrement());
            cm.put("unique", c.isUnique());
            cm.put("defaultValue", c.getDefaultLiteral());
            cols.add(cm);
        }
        t.put("columns", cols);

        List<IndexDefinition> effectiveIndexes = db.collectEffectiveIndexes(meta);
        List<Map<String, Object>> idxs = new ArrayList<>(effectiveIndexes.size());
        for (IndexDefinition idx : effectiveIndexes) {
            Map<String, Object> im = new LinkedHashMap<>();
            im.put("name", idx.getName());
            im.put("columns", idx.getColumns());
            im.put("unique", idx.isUnique());
            im.put("primary", "__pk".equalsIgnoreCase(idx.getName()));
            idxs.add(im);
        }
        t.put("indexes", idxs);

        List<Map<String, Object>> fks = new ArrayList<>(meta.getForeignKeys().size());
        for (ForeignKeyDefinition fk : meta.getForeignKeys()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("name", fk.getConstraintName());
            fm.put("columns", fk.getColumnNames());
            fm.put("referencedTable", fk.getReferencedTable());
            fm.put("referencedColumns", referencedColumns(db, fk));
            fm.put("onDelete", fk.getOnDelete().name());
            fm.put("onUpdate", fk.getOnUpdate().name());
            fks.add(fm);
        }
        t.put("foreignKeys", fks);

        List<Map<String, Object>> checks = new ArrayList<>(meta.getChecks().size());
        for (CheckConstraint chk : meta.getChecks()) {
            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("name", chk.name());
            ch.put("expression", chk.sqlText());
            checks.add(ch);
        }
        t.put("checks", checks);
        return t;
    }

    static Map<String, Object> browseTable(
            SeonDatabase db,
            String tableName,
            int limit,
            int offset,
            String orderBy,
            String dir,
            String filterCol,
            String filterVal
    ) {
        TableMetadata meta = db.getCatalog().getTable(tableName);
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 500));
        int safeOffset = Math.max(0, offset);

        String quotedTable = quoteIdent(meta.getTableName());
        StringBuilder whereClause = new StringBuilder();
        List<Value> params = new ArrayList<>();
        if (filterCol != null && !filterCol.isBlank() && filterVal != null && !filterVal.isEmpty()) {
            ColumnDefinition col = meta.getColumn(filterCol);
            if (col.getType() == DataType.VARCHAR) {
                whereClause.append(" WHERE ").append(quoteIdent(col.getName())).append(" LIKE ?");
                params.add(Value.ofVarchar("%" + filterVal + "%"));
            } else {
                whereClause.append(" WHERE ").append(quoteIdent(col.getName())).append(" = ?");
                params.add(coerceFilterValue(col.getType(), filterVal));
            }
        }

        StringBuilder orderClause = new StringBuilder();
        if (orderBy != null && !orderBy.isBlank()) {
            ColumnDefinition sortCol = meta.getColumn(orderBy);
            String safeDir = "DESC".equalsIgnoreCase(dir) ? "DESC" : "ASC";
            orderClause.append(" ORDER BY ").append(quoteIdent(sortCol.getName())).append(' ').append(safeDir);
        } else if (!meta.getPrimaryKeyColumns().isEmpty()) {
            orderClause.append(" ORDER BY ").append(quoteIdent(meta.getPrimaryKeyColumns().get(0))).append(" DESC");
        }

        EmbeddedSession session = new EmbeddedSession(db);
        long totalCount;
        long hitsBefore = db.getIndexHitCount();
        long scansBefore = db.getFullScanCount();
        long t0 = System.nanoTime();
        try {
            String countSql = "SELECT COUNT(*) FROM " + quotedTable + whereClause;
            QueryResult countRes = session.execute(countSql, params, SqlSession.Expect.QUERY, 0,
                    new StatementLimit(QUERY_TIMEOUT_MS));
            totalCount = countRes.getRows().isEmpty() ? 0L : countRes.getRows().get(0)[0].asLong();

            String dataSql = "SELECT * FROM " + quotedTable + whereClause + orderClause
                    + " LIMIT " + safeLimit + " OFFSET " + safeOffset;
            QueryResult res = session.execute(dataSql, params, SqlSession.Expect.QUERY, safeLimit,
                    new StatementLimit(QUERY_TIMEOUT_MS));
            double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("table", meta.getTableName());
            out.put("totalCount", totalCount);
            out.put("limit", safeLimit);
            out.put("offset", safeOffset);
            out.put("durationMs", durationMs);
            out.put("indexHitsDelta", Math.max(0L, db.getIndexHitCount() - hitsBefore));
            out.put("fullScansDelta", Math.max(0L, db.getFullScanCount() - scansBefore));
            out.put("columns", serializeColumns(res.getColumns()));
            out.put("rows", serializeRows(res.getRows(), safeLimit));
            return out;
        } catch (SQLException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        } finally {
            close(session);
        }
    }

    /** @return empty for a key that names no columns while its parent does not exist */
    private static List<String> referencedColumns(SeonDatabase db, ForeignKeyDefinition fk) {
        return db.getCatalog().hasTable(fk.getReferencedTable())
                ? fk.referencedColumnsIn(db.getCatalog().getTable(fk.getReferencedTable())) : fk.getReferencedColumns();
    }

    static Map<String, Object> buildDdl(SeonDatabase db, String tableName) {
        TableMetadata meta = db.getCatalog().getTable(tableName);
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(meta.getTableName()).append(" (\n");
        List<String> lines = new ArrayList<>();
        for (ColumnDefinition c : meta.getColumns()) {
            StringBuilder line = new StringBuilder("    ");
            line.append(c.getName()).append(' ').append(formatColumnType(c));
            if (!c.isNullable()) {
                line.append(" NOT NULL");
            }
            if (c.isAutoIncrement()) {
                line.append(" AUTO_INCREMENT");
            }
            if (c.getDefaultLiteral() != null) {
                boolean isQuoted = c.getType() == DataType.BINARY
                        || c.getType() == DataType.TIME && !"CURRENT_TIME".equals(c.getDefaultLiteral());
                line.append(" DEFAULT ").append(isQuoted ? "'" + c.getDefaultLiteral().replace("'", "''") + "'" : c.getDefaultLiteral());
            }
            lines.add(line.toString());
        }
        if (!meta.getPrimaryKeyColumns().isEmpty()) {
            lines.add("    PRIMARY KEY (" + String.join(", ", meta.getPrimaryKeyColumns()) + ")");
        }
        for (ForeignKeyDefinition fk : meta.getForeignKeys()) {
            StringBuilder line = new StringBuilder("    ");
            if (fk.getConstraintName() != null && !fk.getConstraintName().isBlank()) {
                line.append("CONSTRAINT ").append(fk.getConstraintName()).append(' ');
            }
            line.append("FOREIGN KEY (").append(String.join(", ", fk.getColumnNames())).append(") REFERENCES ")
                    .append(fk.getReferencedTable());
            List<String> refs = referencedColumns(db, fk);
            if (!refs.isEmpty()) {
                line.append(" (").append(String.join(", ", refs)).append(')');
            }
            if (fk.getOnDelete() != ForeignKeyDefinition.Action.NO_ACTION) {
                line.append(" ON DELETE ").append(fk.getOnDelete().name().replace('_', ' '));
            }
            if (fk.getOnUpdate() != ForeignKeyDefinition.Action.NO_ACTION) {
                line.append(" ON UPDATE ").append(fk.getOnUpdate().name().replace('_', ' '));
            }
            lines.add(line.toString());
        }
        for (CheckConstraint chk : meta.getChecks()) {
            StringBuilder line = new StringBuilder("    ");
            if (chk.name() != null && !chk.name().isBlank()) {
                line.append("CONSTRAINT ").append(chk.name()).append(' ');
            }
            line.append("CHECK (").append(chk.sqlText()).append(')');
            lines.add(line.toString());
        }
        sb.append(String.join(",\n", lines)).append("\n);");

        for (IndexDefinition idx : meta.getIndexes()) {
            sb.append("\n\nCREATE ");
            if (idx.isUnique()) {
                sb.append("UNIQUE ");
            }
            sb.append("INDEX ").append(idx.getName())
                    .append(" ON ").append(meta.getTableName())
                    .append(" (").append(String.join(", ", idx.getColumns())).append(");");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", meta.getTableName());
        out.put("ddl", sb.toString());
        return out;
    }

    static Map<String, Object> executeQuery(SeonDatabase db, String sql, int requestedMaxRows) {
        int maxRows = requestedMaxRows <= 0 ? DEFAULT_MAX_ROWS : Math.min(requestedMaxRows, HARD_MAX_ROWS);
        List<String> statements = splitStatements(sql);
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("SQL query is empty");
        }

        EmbeddedSession session = new EmbeddedSession(db);
        List<Map<String, Object>> results = new ArrayList<>(statements.size());
        long totalStart = System.nanoTime();
        boolean isLeftOpen;
        try {
            for (String stmt : statements) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sql", stmt);
                long hitsBefore = db.getIndexHitCount();
                long scansBefore = db.getFullScanCount();
                long t0 = System.nanoTime();
                try {
                    // Fetch maxRows + 1 to detect truncation accurately without pulling unbounded rows
                    QueryResult res = session.execute(stmt, List.of(), SqlSession.Expect.ANY, maxRows + 1,
                            new StatementLimit(QUERY_TIMEOUT_MS));
                    double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);
                    item.put("ok", true);
                    item.put("durationMs", durationMs);
                    item.put("indexHitsDelta", Math.max(0L, db.getIndexHitCount() - hitsBefore));
                    item.put("fullScansDelta", Math.max(0L, db.getFullScanCount() - scansBefore));
                    if (res.isResultSet()) {
                        List<Value[]> rawRows = res.getRows();
                        boolean truncated = rawRows.size() > maxRows;
                        int count = truncated ? maxRows : rawRows.size();
                        item.put("type", "RESULT_SET");
                        item.put("columns", serializeColumns(res.getColumns()));
                        item.put("rows", serializeRows(rawRows, count));
                        item.put("rowCount", count);
                        item.put("truncated", truncated);
                    } else {
                        item.put("type", "UPDATE");
                        item.put("affectedRows", res.getUpdateCount());
                    }
                } catch (SQLException e) {
                    double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);
                    item.put("ok", false);
                    item.put("durationMs", durationMs);
                    item.put("sqlState", e.getSQLState());
                    item.put("error", e.getMessage());
                    results.add(item);
                    break;
                }
                results.add(item);
            }
        } finally {
            isLeftOpen = session.hasOpenTransaction();
            close(session);
        }
        if (isLeftOpen) {
            String notice = "The transaction was still open at the end of the request and was rolled back";
            Map<String, Object> last = results.getLast();
            if (Boolean.FALSE.equals(last.get("ok"))) {
                last.put("error", last.get("error") + ". " + notice);
            } else {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sql", "ROLLBACK");
                item.put("ok", false);
                item.put("durationMs", 0.0);
                item.put("sqlState", SqlState.INVALID_TRANSACTION_STATE.getCode());
                item.put("error", notice);
                results.add(item);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalDurationMs", round3((System.nanoTime() - totalStart) / 1_000_000.0));
        out.put("results", results);
        return out;
    }

    /** Rolls back what the request left open, so that no lock or transaction outlives it. */
    private static void close(EmbeddedSession session) {
        try {
            session.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Rollback at the end of the request failed: " + e.getMessage(), e);
        }
    }

    static Map<String, Object> checkpoint(SeonDatabase db, Path basePath) {
        long walBefore = fileSize(basePath, ".wal");
        long dbBefore = fileSize(basePath, ".db");
        long t0 = System.nanoTime();
        db.checkpoint();
        double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("durationMs", durationMs);
        out.put("walBytesBefore", walBefore);
        out.put("walBytesAfter", fileSize(basePath, ".wal"));
        out.put("dbBytesBefore", dbBefore);
        out.put("dbBytesAfter", fileSize(basePath, ".db"));
        return out;
    }

    static Map<String, Object> explain(SeonDatabase db, String sql, boolean analyze) {
        List<String> statements = splitStatements(sql);
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("SQL query is empty");
        }
        return QueryExplainer.explain(db, statements.get(0), analyze);
    }

    static Map<String, Object> buildMonitor(SeonDatabase db) {
        TransactionManager.TxStats tx = db.getTransactionManager().inspect();
        LockManager.LockStats locks = db.getLockManager().inspect();
        BufferPoolManager bp = db.getBufferPool();

        Map<String, Object> txMap = new LinkedHashMap<>();
        txMap.put("activeTxIds", tx.activeTxIds());
        txMap.put("activeCount", tx.openTransactionCount());
        txMap.put("openSnapshotCount", tx.openSnapshotCount());
        txMap.put("trackedCommitCount", tx.trackedCommitCount());
        txMap.put("nextTxId", tx.nextTxId());
        txMap.put("safeGcHorizon", tx.safeGcHorizon());
        txMap.put("prunedHorizon", tx.prunedHorizon());

        List<Map<String, Object>> edges = new ArrayList<>(locks.waitForEdges().size());
        for (LockManager.WaitEdge e : locks.waitForEdges()) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("waiterTxId", e.waiterTxId());
            em.put("blockerTxIds", e.blockerTxIds());
            edges.add(em);
        }
        List<Map<String, Object>> tableLocks = new ArrayList<>(locks.activeTableLocks().size());
        for (LockManager.TableLockStatus t : locks.activeTableLocks()) {
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("tableName", t.tableName());
            tm.put("activeReaders", t.activeReaders());
            tm.put("writeLocked", t.writeLocked());
            tableLocks.add(tm);
        }

        Map<String, Object> lockMap = new LinkedHashMap<>();
        lockMap.put("trackedRowLockCount", locks.trackedRowLockCount());
        lockMap.put("contendedRowLockCount", locks.contendedRowLockCount());
        lockMap.put("lockTimeoutMs", locks.lockTimeoutMs());
        lockMap.put("waitForEdges", edges);
        lockMap.put("activeTableLocks", tableLocks);

        Map<String, Object> mvccMap = new LinkedHashMap<>();
        mvccMap.put("versionedPageCount", db.getVersionStore().versionedPageCount());

        Map<String, Object> engineMap = new LinkedHashMap<>();
        engineMap.put("bufferPoolMaxPages", bp.getPoolSize());
        engineMap.put("bufferPoolCachedPages", bp.getCachedPageCount());
        engineMap.put("indexHits", db.getIndexHitCount());
        engineMap.put("fullScans", db.getFullScanCount());
        engineMap.put("poisoned", db.isPoisoned());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timestampMs", System.currentTimeMillis());
        out.put("transactions", txMap);
        out.put("locks", lockMap);
        out.put("mvcc", mvccMap);
        out.put("engine", engineMap);
        return out;
    }

    static Map<String, Object> listSnapshots(SeonDatabase db) {
        List<SeonDatabase.SnapshotInfo> list = db.listSnapshots();
        List<Map<String, Object>> items = new ArrayList<>(list.size());
        for (SeonDatabase.SnapshotInfo info : list) {
            items.add(serializeSnapshot(info));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshots", items);
        return out;
    }

    static Map<String, Object> createSnapshot(SeonDatabase db, String name) {
        long t0 = System.nanoTime();
        SeonDatabase.SnapshotInfo info = db.createSnapshot(name);
        double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("durationMs", durationMs);
        out.put("snapshot", serializeSnapshot(info));
        return out;
    }

    static Map<String, Object> restoreSnapshot(SeonDatabase db, String name) {
        long t0 = System.nanoTime();
        SeonDatabase.SnapshotInfo info = db.restoreSnapshot(name);
        double durationMs = round3((System.nanoTime() - t0) / 1_000_000.0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("durationMs", durationMs);
        out.put("snapshot", serializeSnapshot(info));
        return out;
    }

    static Map<String, Object> deleteSnapshot(SeonDatabase db, String name) {
        boolean deleted = db.deleteSnapshot(name);
        if (!deleted) {
            throw new IllegalArgumentException("Snapshot not found: " + name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", name);
        return out;
    }

    private static Map<String, Object> serializeSnapshot(SeonDatabase.SnapshotInfo s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", s.name());
        m.put("createdAtMs", s.createdAtMs());
        m.put("bytes", s.bytes());
        m.put("tableCount", s.tableCount());
        m.put("mode", s.mode());
        return m;
    }

    /** Splits a SQL script into executable statements, preserving semicolons inside quotes and comments. */
    static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        if (sql == null || sql.isBlank()) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        int len = sql.length();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            char next = i + 1 < len ? sql.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    cur.append(c);
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inSingle) {
                cur.append(c);
                if (c == '\'' && next == '\'') {
                    cur.append(next);
                    i++;
                } else if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                cur.append(c);
                if (c == '"' && next == '"') {
                    cur.append(next);
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '-' && next == '-') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                cur.append(c);
            } else if (c == '"') {
                inDouble = true;
                cur.append(c);
            } else if (c == ';') {
                String trimmed = cur.toString().trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return out;
    }

    private static long countTableRows(EmbeddedSession session, String tableName) {
        try {
            QueryResult res = session.execute("SELECT COUNT(*) FROM " + quoteIdent(tableName),
                    List.of(), SqlSession.Expect.QUERY, 1, new StatementLimit(5_000L));
            return res.getRows().isEmpty() ? 0L : res.getRows().get(0)[0].asLong();
        } catch (Exception e) {
            return -1L;
        }
    }

    private static List<Map<String, Object>> serializeColumns(List<QueryResult.ResultColumn> cols) {
        List<Map<String, Object>> out = new ArrayList<>(cols.size());
        for (QueryResult.ResultColumn col : cols) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", col.label());
            m.put("type", col.type() == null ? "VARCHAR" : col.type().name());
            m.put("nullable", col.nullable());
            out.add(m);
        }
        return out;
    }

    private static List<List<Object>> serializeRows(List<Value[]> rows, int limit) {
        int count = Math.min(rows.size(), limit);
        List<List<Object>> out = new ArrayList<>(count);
        for (int r = 0; r < count; r++) {
            Value[] row = rows.get(r);
            List<Object> vals = new ArrayList<>(row.length);
            for (Value v : row) {
                vals.add(toJsonValue(v));
            }
            out.add(vals);
        }
        return out;
    }

    private static Object toJsonValue(Value v) {
        if (v == null || v.isNull()) {
            return null;
        }
        return switch (v.getType()) {
            case INT -> v.asInt();
            case BIGINT -> v.asLong();
            case DOUBLE -> v.asDouble();
            case BOOLEAN -> v.asBoolean();
            case DECIMAL -> v.asBigDecimal().toPlainString();
            case DATE -> v.asDate().toString();
            case TIMESTAMP -> v.asTimestamp().toString();
            case VARCHAR, TIME -> v.asString();
            case BINARY -> {
                byte[] bytes = v.asBytes();
                yield bytes.length <= SHOWN_BYTES ? v.asString()
                        : Value.ofOwnBytes(Arrays.copyOf(bytes, SHOWN_BYTES)).asString() + "... (" + bytes.length + " bytes)";
            }
        };
    }

    private static Value coerceFilterValue(DataType type, String raw) {
        String trimmed = raw.trim();
        return switch (type) {
            case INT -> Value.ofInt(Integer.parseInt(trimmed));
            case BIGINT -> Value.ofBigInt(Long.parseLong(trimmed));
            case DOUBLE -> Value.ofDouble(Double.parseDouble(trimmed));
            case BOOLEAN -> Value.ofBoolean(Boolean.parseBoolean(trimmed));
            case DECIMAL -> Value.ofDecimal(new java.math.BigDecimal(trimmed));
            case DATE -> Value.ofDate(java.sql.Date.valueOf(trimmed));
            case TIMESTAMP -> Value.ofTimestamp(java.sql.Timestamp.valueOf(trimmed.replace('T', ' ')));
            case TIME -> Value.coerce(Value.ofVarchar(trimmed), type);
            case VARCHAR -> Value.ofVarchar(raw);
            case BINARY -> Value.ofOwnBytes(Value.ofVarchar(trimmed).asBytes());
        };
    }

    private static String formatColumnType(ColumnDefinition c) {
        return switch (c.getType()) {
            case VARCHAR -> c.getLength() > 0 && c.getLength() < 1_000_000
                    ? c.getSqlName() + "(" + c.getLength() + ")" : c.getScale() == 0 ? "TEXT" : c.getSqlName();
            case DECIMAL -> c.getPrecision() > 0
                    ? "DECIMAL(" + c.getPrecision() + "," + c.getScale() + ")" : "DECIMAL";
            case TIME -> c.getScale() > 0 ? "TIME(" + c.getScale() + ")" : "TIME";
            case BINARY -> c.getSqlName() + (c.getLength() > 0 ? "(" + c.getLength() + ")" : "");
            default -> c.getType().name();
        };
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static long fileSize(Path basePath, String suffix) {
        if (basePath == null) {
            return 0L;
        }
        try {
            Path p = Path.of(basePath.toString() + suffix);
            return Files.exists(p) ? Files.size(p) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    static String normalizeDbName(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}

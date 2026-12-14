package com.seonsql.engine;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.catalog.ForeignKeyDefinition;
import com.seonsql.catalog.IndexDefinition;
import com.seonsql.catalog.TableMetadata;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.index.BPlusTree;
import com.seonsql.index.IndexKey;
import com.seonsql.sql.SqlParser;
import com.seonsql.sql.ast.Expr;
import com.seonsql.sql.ast.Statement;
import com.seonsql.storage.RecordId;
import com.seonsql.storage.TableHeap;
import com.seonsql.tx.Transaction;
import com.seonsql.tx.UndoEntry;
import com.seonsql.type.DataType;
import com.seonsql.type.RowCodec;
import com.seonsql.type.Value;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.Lock;

public final class QueryExecutor {
    private final SeonDatabase db;

    public QueryExecutor(SeonDatabase db) {
        this.db = db;
    }

    public QueryResult executeSql(String sql, Transaction tx, List<Value> params) {
        Statement stmt = SqlParser.parse(sql);
        return execute(stmt, tx, params == null ? Collections.emptyList() : params);
    }

    public QueryResult execute(Statement stmt, Transaction tx, List<Value> params) {
        if (stmt instanceof Statement.SelectStmt s) {
            return executeSelect(s, tx, params);
        }
        if (stmt instanceof Statement.InsertStmt s) {
            return executeInsert(s, tx, params);
        }
        if (stmt instanceof Statement.UpdateStmt s) {
            return executeUpdate(s, tx, params);
        }
        if (stmt instanceof Statement.DeleteStmt s) {
            return executeDelete(s, tx, params);
        }
        if (stmt instanceof Statement.CreateTableStmt s) {
            return executeCreateTable(s, tx);
        }
        if (stmt instanceof Statement.DropTableStmt s) {
            return executeDropTable(s, tx);
        }
        if (stmt instanceof Statement.AlterTableStmt s) {
            return executeAlterTable(s, tx);
        }
        if (stmt instanceof Statement.CreateIndexStmt s) {
            return executeCreateIndex(s, tx);
        }
        if (stmt instanceof Statement.DropIndexStmt s) {
            return executeDropIndex(s, tx);
        }
        if (stmt instanceof Statement.CreateSequenceStmt s) {
            return executeCreateSequence(s, tx);
        }
        if (stmt instanceof Statement.DropSequenceStmt s) {
            return executeDropSequence(s, tx);
        }
        if (stmt instanceof Statement.NoOpStmt) {
            return QueryResult.ofUpdate(0);
        }
        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unsupported statement: " + stmt);
    }

    public long nextSequenceValue(String seqName, Transaction tx) {
        long val = db.getCatalog().nextSequenceValue(seqName);
        if (tx != null) {
            tx.markCatalogModified();
        }
        return val;
    }

    private QueryResult executeCreateTable(Statement.CreateTableStmt stmt, Transaction tx) {
        db.acquireWriteLock(tx, stmt.tableName());
        if (db.getCatalog().hasTable(stmt.tableName())) {
            if (stmt.ifNotExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Table already exists: " + stmt.tableName());
        }
        List<IndexDefinition> indexes = new ArrayList<>();
        int uqCounter = 0;
        for (List<String> uqCols : stmt.uniqueConstraints()) {
            uqCounter++;
            indexes.add(new IndexDefinition("__uq_tbl_" + uqCounter, stmt.tableName(), uqCols, true));
        }
        List<ForeignKeyDefinition> resolvedFks = new ArrayList<>();
        for (ForeignKeyDefinition fk : stmt.foreignKeys()) {
            resolvedFks.add(resolveForeignKey(fk));
        }
        TableMetadata meta = new TableMetadata(
                stmt.tableName(),
                stmt.columns(),
                stmt.primaryKeyColumns(),
                resolvedFks,
                indexes,
                List.of(),
                0L
        );
        db.getCatalog().registerTable(meta);
        db.registerTableRuntime(meta);
        tx.addUndo(new UndoEntry.CreateTableUndo(meta.getTableName()));
        tx.markCatalogModified();
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropTable(Statement.DropTableStmt stmt, Transaction tx) {
        db.acquireWriteLock(tx, stmt.tableName());
        if (!db.getCatalog().hasTable(stmt.tableName())) {
            if (stmt.ifExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Table not found: " + stmt.tableName());
        }
        TableMetadata dropped = db.getCatalog().dropTable(stmt.tableName());
        db.unregisterTableRuntime(stmt.tableName());
        tx.addUndo(new UndoEntry.DropTableUndo(dropped));
        tx.markCatalogModified();
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeAlterTable(Statement.AlterTableStmt stmt, Transaction tx) {
        db.acquireWriteLock(tx, stmt.tableName());
        if (!db.getCatalog().hasTable(stmt.tableName())) {
            if (stmt.ifExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Table not found: " + stmt.tableName());
        }
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        switch (stmt.action()) {
            case ADD_COLUMN -> {
                if (meta.getColumnIndex(stmt.addedColumn().getName()) < 0) {
                    meta.addColumn(stmt.addedColumn());
                    tx.markCatalogModified();
                }
            }
            case ADD_FOREIGN_KEY -> {
                meta.addForeignKey(resolveForeignKey(stmt.addedForeignKey()));
                tx.markCatalogModified();
            }
            case ADD_UNIQUE -> {
                if (!stmt.uniqueColumns().isEmpty()) {
                    String idxName = stmt.constraintName() != null && !stmt.constraintName().isBlank()
                            ? stmt.constraintName()
                            : "__uq_alt_" + (meta.getIndexes().size() + 1);
                    boolean exists = meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(idxName));
                    if (!exists) {
                        meta.addIndex(new IndexDefinition(idxName, meta.getTableName(), stmt.uniqueColumns(), true));
                        db.rebuildIndexesForTable(meta);
                        tx.markCatalogModified();
                    }
                }
            }
            case DROP_CONSTRAINT -> {
                meta.getForeignKeys().removeIf(fk -> stmt.droppedName().equalsIgnoreCase(fk.getConstraintName()));
                meta.removeIndex(stmt.droppedName());
                tx.markCatalogModified();
            }
            default -> {
            }
        }
        return QueryResult.ofUpdate(0);
    }

    private ForeignKeyDefinition resolveForeignKey(ForeignKeyDefinition fk) {
        String refCol = fk.getReferencedColumn();
        if ((refCol == null || refCol.isEmpty()) && db.getCatalog().hasTable(fk.getReferencedTable())) {
            TableMetadata refMeta = db.getCatalog().getTable(fk.getReferencedTable());
            if (!refMeta.getPrimaryKeyColumns().isEmpty()) {
                refCol = refMeta.getPrimaryKeyColumns().get(0);
            } else if (!refMeta.getColumns().isEmpty()) {
                refCol = refMeta.getColumns().get(0).getName();
            }
        }
        return new ForeignKeyDefinition(fk.getConstraintName(), fk.getColumnName(), fk.getReferencedTable(), refCol);
    }

    private QueryResult executeCreateIndex(Statement.CreateIndexStmt stmt, Transaction tx) {
        db.acquireWriteLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        boolean exists = meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(stmt.indexName()));
        if (exists) {
            if (stmt.ifNotExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.DUPLICATE_INDEX, "Index already exists: " + stmt.indexName());
        }
        for (String col : stmt.columns()) {
            meta.getColumn(col);
        }
        IndexDefinition idxDef = new IndexDefinition(stmt.indexName(), meta.getTableName(), stmt.columns(), stmt.unique());
        meta.addIndex(idxDef);
        db.rebuildIndexesForTable(meta);
        tx.markCatalogModified();
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropIndex(Statement.DropIndexStmt stmt, Transaction tx) {
        for (TableMetadata meta : db.getCatalog().getAllTables()) {
            boolean found = meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(stmt.indexName()));
            if (found) {
                db.acquireWriteLock(tx, meta.getTableName());
                meta.removeIndex(stmt.indexName());
                db.getIndexesForTable(meta.getTableName()).remove(stmt.indexName().toLowerCase());
                tx.markCatalogModified();
                return QueryResult.ofUpdate(0);
            }
        }
        if (stmt.ifExists()) {
            return QueryResult.ofUpdate(0);
        }
        throw new SeonSqlException(SqlState.INDEX_NOT_FOUND, "Index not found: " + stmt.indexName());
    }

    private QueryResult executeCreateSequence(Statement.CreateSequenceStmt stmt, Transaction tx) {
        db.getCatalog().createSequence(stmt.sequenceName(), stmt.startWith(), stmt.incrementBy(), stmt.ifNotExists());
        tx.markCatalogModified();
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropSequence(Statement.DropSequenceStmt stmt, Transaction tx) {
        db.getCatalog().dropSequence(stmt.sequenceName(), stmt.ifExists());
        tx.markCatalogModified();
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeInsert(Statement.InsertStmt stmt, Transaction tx, List<Value> params) {
        db.acquireWriteLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        TableHeap heap = db.getTableHeap(meta.getTableName());
        List<ColumnDefinition> tableCols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        int[] targetColIndices;
        if (stmt.columns().isEmpty()) {
            targetColIndices = new int[tableCols.size()];
            for (int i = 0; i < tableCols.size(); i++) {
                targetColIndices[i] = i;
            }
        } else {
            targetColIndices = new int[stmt.columns().size()];
            for (int i = 0; i < stmt.columns().size(); i++) {
                int idx = meta.getColumnIndex(stmt.columns().get(i));
                if (idx < 0) {
                    throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + stmt.columns().get(i));
                }
                targetColIndices[i] = idx;
            }
        }

        List<Value> generatedKeys = new ArrayList<>();
        int insertedCount = 0;

        for (List<Expr> rowExprs : stmt.rows()) {
            if (!rowExprs.isEmpty() && rowExprs.size() != targetColIndices.length) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match value count");
            }
            Value[] rowValues = new Value[tableCols.size()];
            boolean[] provided = new boolean[tableCols.size()];

            for (int i = 0; i < rowExprs.size(); i++) {
                int colIdx = targetColIndices[i];
                Expr expr = rowExprs.get(i);
                if (expr instanceof Expr.DefaultExpr) {
                    provided[colIdx] = false;
                } else {
                    Value evaluated = evaluator.eval(expr, null);
                    rowValues[colIdx] = Value.coerce(evaluated, tableCols.get(colIdx).getType());
                    provided[colIdx] = true;
                }
            }

            for (int i = 0; i < tableCols.size(); i++) {
                ColumnDefinition col = tableCols.get(i);
                if (!provided[i] || (col.isAutoIncrement() && (rowValues[i] == null || rowValues[i].isNull()))) {
                    if (col.isAutoIncrement()) {
                        long nextId = meta.nextAutoIncrement();
                        Value idVal = col.getType() == DataType.INT ? Value.ofInt((int) nextId) : Value.ofBigInt(nextId);
                        rowValues[i] = idVal;
                        generatedKeys.add(idVal);
                    } else if (col.getDefaultLiteral() != null) {
                        rowValues[i] = resolveDefaultValue(col);
                    } else {
                        rowValues[i] = Value.ofNull(col.getType());
                    }
                } else if (col.isAutoIncrement() && !rowValues[i].isNull()) {
                    meta.advanceAutoIncrement(rowValues[i].asLong());
                    generatedKeys.add(rowValues[i]);
                }

                if (!col.isNullable() && (rowValues[i] == null || rowValues[i].isNull())) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
            }

            validateForeignKeys(meta, rowValues, tx);

            int pagesBefore = db.getBufferPool().getDiskManager().getTotalPageCount();
            for (int pid : meta.getPageIds()) {
                db.captureBeforePage(tx, pid);
            }

            byte[] encoded = RowCodec.encode(rowValues, tableCols);
            RecordId rid = heap.insert(encoded);
            try {
                db.insertIntoIndexes(meta, rowValues, rid);
            } catch (RuntimeException e) {
                heap.delete(rid);
                throw e;
            }

            tx.recordDirtyPage(rid.pageId());
            int pagesAfter = db.getBufferPool().getDiskManager().getTotalPageCount();
            for (int p = pagesBefore; p < pagesAfter; p++) {
                tx.recordDirtyPage(p);
            }
            tx.markCatalogModified();
            tx.addUndo(new UndoEntry.InsertUndo(meta.getTableName(), rid, rowValues));
            insertedCount++;
        }

        return QueryResult.ofUpdate(insertedCount, generatedKeys);
    }

    private QueryResult executeUpdate(Statement.UpdateStmt stmt, Transaction tx, List<Value> params) {
        db.acquireWriteLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        TableHeap heap = db.getTableHeap(meta.getTableName());
        List<ColumnDefinition> cols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta.getTableName(), stmt.alias(), cols);

        List<LocatedRow> candidates = fetchCandidates(meta, heap, stmt.where(), evaluator);
        int updatedCount = 0;

        for (LocatedRow lr : candidates) {
            RowContext ctx = new RowContext(layout, lr.values);
            if (stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                continue;
            }
            Value[] newValues = Arrays.copyOf(lr.values, lr.values.length);
            for (Statement.SetClause sc : stmt.assignments()) {
                int colIdx = meta.getColumnIndex(sc.columnName());
                if (colIdx < 0) {
                    throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + sc.columnName());
                }
                ColumnDefinition col = cols.get(colIdx);
                Value v = sc.value() instanceof Expr.DefaultExpr
                        ? resolveDefaultValue(col)
                        : Value.coerce(evaluator.eval(sc.value(), ctx), col.getType());
                if (!col.isNullable() && v.isNull()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
                newValues[colIdx] = v;
            }

            validateForeignKeys(meta, newValues, tx);

            int pagesBefore = db.getBufferPool().getDiskManager().getTotalPageCount();
            db.captureBeforePage(tx, lr.rid.pageId());
            byte[] oldBytes = lr.rawBytes;
            byte[] newBytes = RowCodec.encode(newValues, cols);

            db.deleteFromIndexes(meta, lr.values, lr.rid);
            RecordId newRid = heap.update(lr.rid, newBytes);
            try {
                db.insertIntoIndexes(meta, newValues, newRid);
            } catch (RuntimeException e) {
                RecordId reverted = heap.update(newRid, oldBytes);
                db.insertIntoIndexes(meta, lr.values, reverted);
                throw e;
            }

            tx.recordDirtyPage(lr.rid.pageId());
            tx.recordDirtyPage(newRid.pageId());
            int pagesAfter = db.getBufferPool().getDiskManager().getTotalPageCount();
            for (int p = pagesBefore; p < pagesAfter; p++) {
                tx.recordDirtyPage(p);
            }
            if (pagesAfter > pagesBefore) {
                tx.markCatalogModified();
            }
            tx.addUndo(new UndoEntry.UpdateUndo(meta.getTableName(), newRid, oldBytes, lr.values, newValues));
            updatedCount++;
        }

        return QueryResult.ofUpdate(updatedCount);
    }

    private QueryResult executeDelete(Statement.DeleteStmt stmt, Transaction tx, List<Value> params) {
        db.acquireWriteLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        TableHeap heap = db.getTableHeap(meta.getTableName());
        List<ColumnDefinition> cols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta.getTableName(), stmt.alias(), cols);

        List<LocatedRow> candidates = fetchCandidates(meta, heap, stmt.where(), evaluator);
        int deletedCount = 0;

        for (LocatedRow lr : candidates) {
            RowContext ctx = new RowContext(layout, lr.values);
            if (stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                continue;
            }
            validateNoReferencingChildren(meta, lr.values);
            db.captureBeforePage(tx, lr.rid.pageId());
            db.deleteFromIndexes(meta, lr.values, lr.rid);
            heap.delete(lr.rid);
            tx.recordDirtyPage(lr.rid.pageId());
            tx.addUndo(new UndoEntry.DeleteUndo(meta.getTableName(), lr.rawBytes, lr.values));
            deletedCount++;
        }

        return QueryResult.ofUpdate(deletedCount);
    }

    public QueryResult executeSelect(Statement.SelectStmt stmt, Transaction tx, List<Value> params) {
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        if (stmt.from() == null) {
            List<QueryResult.ResultColumn> resultCols = new ArrayList<>();
            Value[] row = new Value[stmt.items().size()];
            for (int i = 0; i < stmt.items().size(); i++) {
                Statement.SelectItem item = stmt.items().get(i);
                Value v = evaluator.eval(item.expr(), null);
                row[i] = v;
                String label = item.alias() != null ? item.alias() : inferLabel(item.expr(), i);
                DataType dt = v.getType() != null ? v.getType() : DataType.VARCHAR;
                resultCols.add(new QueryResult.ResultColumn("", label, label, dt, true));
            }
            return QueryResult.ofResultSet(resultCols, Collections.singletonList(row));
        }

        if (stmt.from() != null && !db.getCatalog().hasTable(stmt.from().tableName())) {
            if ("sequences".equalsIgnoreCase(stmt.from().tableName())) {
                return executeVirtualSequencesQuery();
            }
        }

        Set<String> tableNamesToLock = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        tableNamesToLock.add(stmt.from().tableName());
        for (Statement.JoinClause jc : stmt.joins()) {
            tableNamesToLock.add(jc.table().tableName());
        }

        List<Lock> acquiredReadLocks = new ArrayList<>();
        try {
            if (stmt.forUpdate()) {
                for (String tn : tableNamesToLock) {
                    db.acquireWriteLock(tx, tn);
                }
            } else {
                for (String tn : tableNamesToLock) {
                    Lock lock = db.acquireStatementReadLock(tx, tn);
                    if (lock != null) {
                        acquiredReadLocks.add(lock);
                    }
                }
            }

            TableMetadata baseMeta = db.getCatalog().getTable(stmt.from().tableName());
            TableHeap baseHeap = db.getTableHeap(baseMeta.getTableName());
            RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
            layout.addTable(baseMeta.getTableName(), stmt.from().alias(), baseMeta.getColumns());

            List<Value[]> workingRows;
            if (stmt.joins().isEmpty()) {
                List<LocatedRow> candidates = fetchCandidates(baseMeta, baseHeap, stmt.where(), evaluator);
                workingRows = new ArrayList<>(candidates.size());
                for (LocatedRow lr : candidates) {
                    workingRows.add(lr.values);
                }
            } else {
                List<TableHeap.HeapRow> baseScan = baseHeap.scanAll();
                db.recordFullScan();
                workingRows = new ArrayList<>(baseScan.size());
                for (TableHeap.HeapRow hr : baseScan) {
                    workingRows.add(RowCodec.decode(hr.data(), baseMeta.getColumns()));
                }
                for (Statement.JoinClause jc : stmt.joins()) {
                    workingRows = executeJoin(layout, workingRows, jc, evaluator);
                }
            }

            List<RowContext> filtered = new ArrayList<>();
            for (Value[] rowVals : workingRows) {
                RowContext ctx = new RowContext(layout, rowVals);
                if (stmt.where() == null || evaluator.evalBoolean(stmt.where(), ctx)) {
                    filtered.add(ctx);
                }
            }

            boolean hasAggregate = !stmt.groupBy().isEmpty()
                    || stmt.having() != null
                    || stmt.items().stream().anyMatch(it -> !it.allColumns() && ExprEvaluator.containsAggregate(it.expr()));

            List<Statement.SelectItem> expandedItems = expandSelectItems(stmt.items(), layout);
            List<QueryResult.ResultColumn> resultColumns = buildResultColumns(expandedItems, layout);

            List<ProjectedRow> projected;
            if (hasAggregate) {
                projected = executeAggregation(stmt, expandedItems, filtered, evaluator);
            } else {
                projected = new ArrayList<>(filtered.size());
                for (RowContext ctx : filtered) {
                    Value[] out = new Value[expandedItems.size()];
                    for (int i = 0; i < expandedItems.size(); i++) {
                        out[i] = evaluator.eval(expandedItems.get(i).expr(), ctx);
                    }
                    projected.add(new ProjectedRow(out, ctx, null));
                }
            }

            if (!stmt.orderBy().isEmpty()) {
                Map<String, Integer> aliasToProjection = new HashMap<>();
                for (int i = 0; i < resultColumns.size(); i++) {
                    aliasToProjection.put(resultColumns.get(i).label().toLowerCase(), i);
                }
                projected.sort((a, b) -> compareOrderBy(a, b, stmt.orderBy(), aliasToProjection, evaluator, hasAggregate));
            }

            List<Value[]> finalRows = new ArrayList<>(projected.size());
            if (stmt.distinct()) {
                Set<List<Value>> seen = new LinkedHashSet<>();
                for (ProjectedRow pr : projected) {
                    List<Value> key = Arrays.asList(pr.values);
                    if (seen.add(key)) {
                        finalRows.add(pr.values);
                    }
                }
            } else {
                for (ProjectedRow pr : projected) {
                    finalRows.add(pr.values);
                }
            }

            int offsetVal = 0;
            if (stmt.offset() != null) {
                Value ov = evaluator.eval(stmt.offset(), null);
                if (!ov.isNull()) {
                    offsetVal = Math.max(0, ov.asInt());
                }
            }
            Integer limitVal = null;
            if (stmt.limit() != null) {
                Value lv = evaluator.eval(stmt.limit(), null);
                if (!lv.isNull()) {
                    limitVal = Math.max(0, lv.asInt());
                }
            }

            if (offsetVal > 0 || limitVal != null) {
                int fromIdx = Math.min(offsetVal, finalRows.size());
                int toIdx = limitVal == null ? finalRows.size() : Math.min(finalRows.size(), fromIdx + limitVal);
                finalRows = new ArrayList<>(finalRows.subList(fromIdx, toIdx));
            }

            return QueryResult.ofResultSet(resultColumns, finalRows);
        } finally {
            for (int i = acquiredReadLocks.size() - 1; i >= 0; i--) {
                acquiredReadLocks.get(i).unlock();
            }
        }
    }

    private List<Value[]> executeJoin(
            RowContext.SchemaLayout layout,
            List<Value[]> leftRows,
            Statement.JoinClause jc,
            ExprEvaluator evaluator
    ) {
        TableMetadata rightMeta = db.getCatalog().getTable(jc.table().tableName());
        TableHeap rightHeap = db.getTableHeap(rightMeta.getTableName());
        List<ColumnDefinition> rightCols = rightMeta.getColumns();
        int leftWidth = layout.size();
        layout.addTable(rightMeta.getTableName(), jc.table().alias(), rightCols);
        int rightWidth = rightCols.size();

        List<TableHeap.HeapRow> rightScan = rightHeap.scanAll();
        List<Value[]> rightRows = new ArrayList<>(rightScan.size());
        for (TableHeap.HeapRow hr : rightScan) {
            rightRows.add(RowCodec.decode(hr.data(), rightCols));
        }

        EquiJoinKeys equi = extractEquiJoinKeys(jc.onCondition(), layout, leftWidth);
        if (equi != null && (jc.joinType() == Statement.JoinType.INNER || jc.joinType() == Statement.JoinType.LEFT)) {
            return executeHashJoin(leftRows, rightRows, leftWidth, rightWidth, equi, jc.joinType(), layout, jc.onCondition(), evaluator);
        }

        List<Value[]> joined = new ArrayList<>();
        if (jc.joinType() == Statement.JoinType.RIGHT) {
            for (Value[] rr : rightRows) {
                boolean matched = false;
                for (Value[] lr : leftRows) {
                    Value[] combined = concat(lr, rr);
                    if (jc.onCondition() == null || evaluator.evalBoolean(jc.onCondition(), new RowContext(layout, combined))) {
                        joined.add(combined);
                        matched = true;
                    }
                }
                if (!matched) {
                    joined.add(concat(nullArray(leftWidth), rr));
                }
            }
            return joined;
        }

        for (Value[] lr : leftRows) {
            boolean matched = false;
            for (Value[] rr : rightRows) {
                Value[] combined = concat(lr, rr);
                if (jc.joinType() == Statement.JoinType.CROSS
                        || jc.onCondition() == null
                        || evaluator.evalBoolean(jc.onCondition(), new RowContext(layout, combined))) {
                    joined.add(combined);
                    matched = true;
                }
            }
            if (!matched && jc.joinType() == Statement.JoinType.LEFT) {
                joined.add(concat(lr, nullArray(rightWidth)));
            }
        }
        return joined;
    }

    private List<Value[]> executeHashJoin(
            List<Value[]> leftRows,
            List<Value[]> rightRows,
            int leftWidth,
            int rightWidth,
            EquiJoinKeys equi,
            Statement.JoinType joinType,
            RowContext.SchemaLayout layout,
            Expr fullOnCondition,
            ExprEvaluator evaluator
    ) {
        Map<Value, List<Value[]>> hashTable = new HashMap<>(rightRows.size() * 2);
        int rightLocalIdx = equi.rightIndex - leftWidth;
        for (Value[] rr : rightRows) {
            Value key = rr[rightLocalIdx];
            if (!key.isNull()) {
                hashTable.computeIfAbsent(key, k -> new ArrayList<>(2)).add(rr);
            }
        }
        List<Value[]> result = new ArrayList<>();
        for (Value[] lr : leftRows) {
            Value key = lr[equi.leftIndex];
            List<Value[]> bucket = key.isNull() ? null : hashTable.get(key);
            boolean matched = false;
            if (bucket != null) {
                for (Value[] rr : bucket) {
                    Value[] combined = concat(lr, rr);
                    if (evaluator.evalBoolean(fullOnCondition, new RowContext(layout, combined))) {
                        result.add(combined);
                        matched = true;
                    }
                }
            }
            if (!matched && joinType == Statement.JoinType.LEFT) {
                result.add(concat(lr, nullArray(rightWidth)));
            }
        }
        return result;
    }

    private EquiJoinKeys extractEquiJoinKeys(Expr on, RowContext.SchemaLayout layout, int leftWidth) {
        if (on == null) {
            return null;
        }
        if (on instanceof Expr.Binary b && "=".equals(b.op())) {
            if (b.left() instanceof Expr.ColumnRef lref && b.right() instanceof Expr.ColumnRef rref) {
                int lIdx = layout.resolve(lref.qualifier(), lref.columnName());
                int rIdx = layout.resolve(rref.qualifier(), rref.columnName());
                if (lIdx < leftWidth && rIdx >= leftWidth) {
                    return new EquiJoinKeys(lIdx, rIdx);
                }
                if (rIdx < leftWidth && lIdx >= leftWidth) {
                    return new EquiJoinKeys(rIdx, lIdx);
                }
            }
        }
        if (on instanceof Expr.Binary b && "AND".equalsIgnoreCase(b.op())) {
            EquiJoinKeys left = extractEquiJoinKeys(b.left(), layout, leftWidth);
            if (left != null) {
                return left;
            }
            return extractEquiJoinKeys(b.right(), layout, leftWidth);
        }
        return null;
    }

    private List<ProjectedRow> executeAggregation(
            Statement.SelectStmt stmt,
            List<Statement.SelectItem> expandedItems,
            List<RowContext> filtered,
            ExprEvaluator evaluator
    ) {
        Map<List<Value>, List<RowContext>> groups = new LinkedHashMap<>();
        if (stmt.groupBy().isEmpty()) {
            groups.put(List.of(), filtered);
        } else {
            for (RowContext ctx : filtered) {
                List<Value> gKey = new ArrayList<>(stmt.groupBy().size());
                for (Expr gExpr : stmt.groupBy()) {
                    gKey.add(evaluator.eval(gExpr, ctx));
                }
                groups.computeIfAbsent(gKey, k -> new ArrayList<>()).add(ctx);
            }
        }

        List<ProjectedRow> projected = new ArrayList<>();
        for (List<RowContext> groupRows : groups.values()) {
            if (groupRows.isEmpty() && !stmt.groupBy().isEmpty()) {
                continue;
            }
            if (stmt.having() != null) {
                Value hv = evaluator.evalAggregateExpr(stmt.having(), groupRows);
                if (hv.isNull() || !hv.asBoolean()) {
                    continue;
                }
            }
            Value[] out = new Value[expandedItems.size()];
            for (int i = 0; i < expandedItems.size(); i++) {
                out[i] = evaluator.evalAggregateExpr(expandedItems.get(i).expr(), groupRows);
            }
            projected.add(new ProjectedRow(out, groupRows.isEmpty() ? null : groupRows.get(0), groupRows));
        }
        return projected;
    }

    private int compareOrderBy(
            ProjectedRow a,
            ProjectedRow b,
            List<Statement.OrderByItem> orderBy,
            Map<String, Integer> aliasToProjection,
            ExprEvaluator evaluator,
            boolean hasAggregate
    ) {
        for (Statement.OrderByItem item : orderBy) {
            Value va = evalOrderExpr(a, item.expr(), aliasToProjection, evaluator, hasAggregate);
            Value vb = evalOrderExpr(b, item.expr(), aliasToProjection, evaluator, hasAggregate);
            if (va.isNull() && vb.isNull()) {
                continue;
            }
            if (va.isNull()) {
                if (item.nullsFirst() != null) {
                    return item.nullsFirst() ? -1 : 1;
                }
                return item.ascending() ? -1 : 1;
            }
            if (vb.isNull()) {
                if (item.nullsFirst() != null) {
                    return item.nullsFirst() ? 1 : -1;
                }
                return item.ascending() ? 1 : -1;
            }
            int cmp = va.compareTo(vb);
            if (cmp != 0) {
                return item.ascending() ? cmp : -cmp;
            }
        }
        return 0;
    }

    private Value evalOrderExpr(
            ProjectedRow pr,
            Expr expr,
            Map<String, Integer> aliasToProjection,
            ExprEvaluator evaluator,
            boolean hasAggregate
    ) {
        if (expr instanceof Expr.ColumnRef ref && ref.qualifier() == null) {
            Integer projIdx = aliasToProjection.get(ref.columnName().toLowerCase());
            if (projIdx != null) {
                return pr.values[projIdx];
            }
        }
        if (hasAggregate && pr.groupRows != null) {
            return evaluator.evalAggregateExpr(expr, pr.groupRows);
        }
        return evaluator.eval(expr, pr.context);
    }

    private List<Statement.SelectItem> expandSelectItems(List<Statement.SelectItem> items, RowContext.SchemaLayout layout) {
        List<Statement.SelectItem> expanded = new ArrayList<>();
        for (Statement.SelectItem item : items) {
            if (item.allColumns()) {
                for (RowContext.ColumnSlot slot : layout.getSlotsForQualifier(item.tableQualifier())) {
                    String qual = slot.alias() != null ? slot.alias() : slot.tableName();
                    expanded.add(new Statement.SelectItem(new Expr.ColumnRef(qual, slot.columnName()), slot.columnName(), false, null));
                }
            } else {
                expanded.add(item);
            }
        }
        return expanded;
    }

    private List<QueryResult.ResultColumn> buildResultColumns(List<Statement.SelectItem> items, RowContext.SchemaLayout layout) {
        List<QueryResult.ResultColumn> cols = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Statement.SelectItem item = items.get(i);
            Expr expr = item.expr();
            if (expr instanceof Expr.ColumnRef ref) {
                int idx = layout.resolve(ref.qualifier(), ref.columnName());
                RowContext.ColumnSlot slot = layout.getSlots().get(idx);
                String label = item.alias() != null ? item.alias() : slot.columnName();
                cols.add(new QueryResult.ResultColumn(slot.tableName(), slot.columnName(), label, slot.type(), slot.nullable()));
            } else {
                String label = item.alias() != null ? item.alias() : inferLabel(expr, i);
                DataType type = inferExprType(expr);
                cols.add(new QueryResult.ResultColumn("", label, label, type, true));
            }
        }
        return cols;
    }

    private DataType inferExprType(Expr expr) {
        if (expr instanceof Expr.FunctionCall fn) {
            return switch (fn.name().toUpperCase()) {
                case "COUNT" -> DataType.BIGINT;
                case "AVG" -> DataType.DOUBLE;
                case "SUM" -> DataType.DECIMAL;
                case "CURRENT_TIMESTAMP", "NOW" -> DataType.TIMESTAMP;
                case "CURRENT_DATE" -> DataType.DATE;
                case "LENGTH", "CHAR_LENGTH" -> DataType.INT;
                default -> DataType.VARCHAR;
            };
        }
        if (expr instanceof Expr.CastExpr c) {
            return c.targetType();
        }
        if (expr instanceof Expr.Literal lit && lit.value().getType() != null) {
            return lit.value().getType();
        }
        if (expr instanceof Expr.NextValueExpr) {
            return DataType.BIGINT;
        }
        return DataType.VARCHAR;
    }

    private String inferLabel(Expr expr, int index) {
        if (expr instanceof Expr.ColumnRef ref) {
            return ref.columnName();
        }
        if (expr instanceof Expr.FunctionCall fn) {
            return fn.name().toLowerCase() + "_" + (index + 1);
        }
        return "col_" + (index + 1);
    }

    private List<LocatedRow> fetchCandidates(TableMetadata meta, TableHeap heap, Expr where, ExprEvaluator evaluator) {
        if (where != null) {
            List<RecordId> indexRids = tryIndexLookup(meta, where, evaluator);
            if (indexRids != null) {
                db.recordIndexHit();
                List<LocatedRow> rows = new ArrayList<>(indexRids.size());
                Set<RecordId> uniqueRids = new LinkedHashSet<>(indexRids);
                for (RecordId rid : uniqueRids) {
                    byte[] raw = heap.read(rid);
                    if (raw != null) {
                        rows.add(new LocatedRow(rid, raw, RowCodec.decode(raw, meta.getColumns())));
                    }
                }
                return rows;
            }
        }
        db.recordFullScan();
        List<TableHeap.HeapRow> scan = heap.scanAll();
        List<LocatedRow> rows = new ArrayList<>(scan.size());
        for (TableHeap.HeapRow hr : scan) {
            rows.add(new LocatedRow(hr.rid(), hr.data(), RowCodec.decode(hr.data(), meta.getColumns())));
        }
        return rows;
    }

    private List<RecordId> tryIndexLookup(TableMetadata meta, Expr where, ExprEvaluator evaluator) {
        List<Expr> conjuncts = new ArrayList<>();
        flattenAnd(where, conjuncts);

        Map<String, BPlusTree> indexTrees = db.getIndexesForTable(meta.getTableName());
        List<IndexDefinition> indexDefs = db.collectEffectiveIndexes(meta);

        for (IndexDefinition def : indexDefs) {
            if (def.getColumns().size() != 1) {
                continue;
            }
            String idxCol = def.getColumns().get(0);
            BPlusTree tree = indexTrees.get(def.getName().toLowerCase());
            if (tree == null) {
                continue;
            }
            ColumnDefinition colDef = meta.getColumn(idxCol);

            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.Binary b && "=".equals(b.op())) {
                    Value targetVal = extractConstantForColumn(b.left(), b.right(), idxCol, colDef.getType(), evaluator);
                    if (targetVal != null && !targetVal.isNull()) {
                        return tree.get(new IndexKey(targetVal));
                    }
                }
                if (pred instanceof Expr.InList inList && !inList.negated() && matchesColumn(inList.expr(), idxCol)) {
                    List<RecordId> rids = new ArrayList<>();
                    boolean allConst = true;
                    for (Expr valExpr : inList.values()) {
                        if (!isConstantExpr(valExpr)) {
                            allConst = false;
                            break;
                        }
                        Value v = Value.coerce(evaluator.eval(valExpr, null), colDef.getType());
                        if (!v.isNull()) {
                            rids.addAll(tree.get(new IndexKey(v)));
                        }
                    }
                    if (allConst) {
                        return rids;
                    }
                }
            }

            Value low = null;
            boolean lowInc = false;
            Value high = null;
            boolean highInc = false;
            boolean hasRange = false;

            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.Between bet && !bet.negated() && matchesColumn(bet.expr(), idxCol)
                        && isConstantExpr(bet.low()) && isConstantExpr(bet.high())) {
                    Value lo = Value.coerce(evaluator.eval(bet.low(), null), colDef.getType());
                    Value hi = Value.coerce(evaluator.eval(bet.high(), null), colDef.getType());
                    if (!lo.isNull() && !hi.isNull()) {
                        low = lo;
                        lowInc = true;
                        high = hi;
                        highInc = true;
                        hasRange = true;
                    }
                } else if (pred instanceof Expr.Binary b) {
                    String op = b.op();
                    if ((">".equals(op) || ">=".equals(op) || "<".equals(op) || "<=".equals(op))) {
                        if (matchesColumn(b.left(), idxCol) && isConstantExpr(b.right())) {
                            Value v = Value.coerce(evaluator.eval(b.right(), null), colDef.getType());
                            if (!v.isNull()) {
                                if (">".equals(op) || ">=".equals(op)) {
                                    low = v;
                                    lowInc = ">=".equals(op);
                                    hasRange = true;
                                } else {
                                    high = v;
                                    highInc = "<=".equals(op);
                                    hasRange = true;
                                }
                            }
                        } else if (matchesColumn(b.right(), idxCol) && isConstantExpr(b.left())) {
                            Value v = Value.coerce(evaluator.eval(b.left(), null), colDef.getType());
                            if (!v.isNull()) {
                                if ("<".equals(op) || "<=".equals(op)) {
                                    low = v;
                                    lowInc = "<=".equals(op);
                                    hasRange = true;
                                } else {
                                    high = v;
                                    highInc = ">=".equals(op);
                                    hasRange = true;
                                }
                            }
                        }
                    }
                }
            }

            if (hasRange) {
                IndexKey lowKey = low == null ? null : new IndexKey(low);
                IndexKey highKey = high == null ? null : new IndexKey(high);
                return tree.rangeScan(lowKey, lowInc, highKey, highInc);
            }
        }
        return null;
    }

    private void flattenAnd(Expr expr, List<Expr> out) {
        if (expr instanceof Expr.Binary b && "AND".equalsIgnoreCase(b.op())) {
            flattenAnd(b.left(), out);
            flattenAnd(b.right(), out);
        } else {
            out.add(expr);
        }
    }

    private Value extractConstantForColumn(Expr left, Expr right, String colName, DataType type, ExprEvaluator evaluator) {
        if (matchesColumn(left, colName) && isConstantExpr(right)) {
            return Value.coerce(evaluator.eval(right, null), type);
        }
        if (matchesColumn(right, colName) && isConstantExpr(left)) {
            return Value.coerce(evaluator.eval(left, null), type);
        }
        return null;
    }

    private boolean matchesColumn(Expr expr, String colName) {
        return expr instanceof Expr.ColumnRef ref && ref.columnName().equalsIgnoreCase(colName);
    }

    private boolean isConstantExpr(Expr expr) {
        if (expr instanceof Expr.Literal || expr instanceof Expr.Parameter) {
            return true;
        }
        if (expr instanceof Expr.Unary u) {
            return isConstantExpr(u.expr());
        }
        if (expr instanceof Expr.CastExpr c) {
            return isConstantExpr(c.expr());
        }
        return false;
    }

    private void validateForeignKeys(TableMetadata meta, Value[] rowValues, Transaction tx) {
        for (ForeignKeyDefinition fk : meta.getForeignKeys()) {
            int colIdx = meta.getColumnIndex(fk.getColumnName());
            if (colIdx < 0) {
                continue;
            }
            Value fkVal = rowValues[colIdx];
            if (fkVal == null || fkVal.isNull()) {
                continue;
            }
            if (!db.getCatalog().hasTable(fk.getReferencedTable())) {
                continue;
            }
            TableMetadata refMeta = db.getCatalog().getTable(fk.getReferencedTable());
            String refColName = fk.getReferencedColumn();
            if (refColName == null || refColName.isEmpty()) {
                refColName = refMeta.getPrimaryKeyColumns().isEmpty()
                        ? refMeta.getColumns().get(0).getName()
                        : refMeta.getPrimaryKeyColumns().get(0);
            }
            int refColIdx = refMeta.getColumnIndex(refColName);
            if (refColIdx < 0) {
                continue;
            }
            Value coercedRefVal = Value.coerce(fkVal, refMeta.getColumns().get(refColIdx).getType());
            boolean found = existsValueInTable(refMeta, refColName, refColIdx, coercedRefVal);
            if (!found) {
                throw new SeonSqlException(
                        SqlState.FOREIGN_KEY_VIOLATION,
                        "Foreign key violation on " + meta.getTableName() + "." + fk.getColumnName() + " = " + fkVal
                );
            }
        }
    }

    private void validateNoReferencingChildren(TableMetadata parentMeta, Value[] deletedValues) {
        for (TableMetadata childMeta : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition fk : childMeta.getForeignKeys()) {
                if (!fk.getReferencedTable().equalsIgnoreCase(parentMeta.getTableName())) {
                    continue;
                }
                String refCol = fk.getReferencedColumn();
                if (refCol == null || refCol.isEmpty()) {
                    refCol = parentMeta.getPrimaryKeyColumns().isEmpty()
                            ? parentMeta.getColumns().get(0).getName()
                            : parentMeta.getPrimaryKeyColumns().get(0);
                }
                int parentColIdx = parentMeta.getColumnIndex(refCol);
                int childColIdx = childMeta.getColumnIndex(fk.getColumnName());
                if (parentColIdx < 0 || childColIdx < 0) {
                    continue;
                }
                Value parentVal = deletedValues[parentColIdx];
                if (parentVal == null || parentVal.isNull()) {
                    continue;
                }
                Value coerced = Value.coerce(parentVal, childMeta.getColumns().get(childColIdx).getType());
                if (existsValueInTable(childMeta, fk.getColumnName(), childColIdx, coerced)) {
                    throw new SeonSqlException(
                            SqlState.FOREIGN_KEY_VIOLATION,
                            "Cannot delete referenced row in " + parentMeta.getTableName() + " referenced by " + childMeta.getTableName()
                    );
                }
            }
        }
    }

    private boolean existsValueInTable(TableMetadata meta, String colName, int colIdx, Value val) {
        Map<String, BPlusTree> indexes = db.getIndexesForTable(meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
            if (def.getColumns().size() == 1 && def.getColumns().get(0).equalsIgnoreCase(colName)) {
                BPlusTree tree = indexes.get(def.getName().toLowerCase());
                if (tree != null) {
                    return tree.containsKey(new IndexKey(val));
                }
            }
        }
        TableHeap heap = db.getTableHeap(meta.getTableName());
        for (TableHeap.HeapRow hr : heap.scanAll()) {
            Value[] row = RowCodec.decode(hr.data(), meta.getColumns());
            if (!row[colIdx].isNull() && row[colIdx].compareTo(val) == 0) {
                return true;
            }
        }
        return false;
    }

    private Value resolveDefaultValue(ColumnDefinition col) {
        String lit = col.getDefaultLiteral();
        if (lit == null) {
            return Value.ofNull(col.getType());
        }
        if ("CURRENT_TIMESTAMP".equalsIgnoreCase(lit)) {
            return Value.coerce(Value.ofTimestamp(Timestamp.from(Instant.now())), col.getType());
        }
        if ("CURRENT_DATE".equalsIgnoreCase(lit)) {
            return Value.coerce(Value.ofDate(Date.valueOf(LocalDate.now())), col.getType());
        }
        return Value.coerce(Value.ofVarchar(lit), col.getType());
    }

    private QueryResult executeVirtualSequencesQuery() {
        List<QueryResult.ResultColumn> cols = List.of(
                new QueryResult.ResultColumn("sequences", "SEQUENCE_CATALOG", "SEQUENCE_CATALOG", DataType.VARCHAR, true),
                new QueryResult.ResultColumn("sequences", "SEQUENCE_SCHEMA", "SEQUENCE_SCHEMA", DataType.VARCHAR, true),
                new QueryResult.ResultColumn("sequences", "SEQUENCE_NAME", "SEQUENCE_NAME", DataType.VARCHAR, false),
                new QueryResult.ResultColumn("sequences", "BASE_VALUE", "BASE_VALUE", DataType.BIGINT, true),
                new QueryResult.ResultColumn("sequences", "START_VALUE", "START_VALUE", DataType.BIGINT, true),
                new QueryResult.ResultColumn("sequences", "MINIMUM_VALUE", "MINIMUM_VALUE", DataType.BIGINT, true),
                new QueryResult.ResultColumn("sequences", "MAXIMUM_VALUE", "MAXIMUM_VALUE", DataType.BIGINT, true),
                new QueryResult.ResultColumn("sequences", "INCREMENT", "INCREMENT", DataType.BIGINT, true)
        );
        List<Value[]> rows = new ArrayList<>();
        for (com.seonsql.catalog.SequenceMetadata seq : db.getCatalog().getAllSequences()) {
            rows.add(new Value[]{
                    Value.ofVarchar("PUBLIC"),
                    Value.ofVarchar("PUBLIC"),
                    Value.ofVarchar(seq.getName()),
                    Value.ofBigInt(seq.currentNextValue()),
                    Value.ofBigInt(1L),
                    Value.ofBigInt(1L),
                    Value.ofBigInt(Long.MAX_VALUE),
                    Value.ofBigInt(seq.getIncrementBy())
            });
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private Value[] concat(Value[] a, Value[] b) {
        Value[] res = new Value[a.length + b.length];
        System.arraycopy(a, 0, res, 0, a.length);
        System.arraycopy(b, 0, res, a.length, b.length);
        return res;
    }

    private Value[] nullArray(int len) {
        Value[] arr = new Value[len];
        Arrays.fill(arr, Value.NULL);
        return arr;
    }

    private record LocatedRow(RecordId rid, byte[] rawBytes, Value[] values) {
    }

    private record EquiJoinKeys(int leftIndex, int rightIndex) {
    }

    private record ProjectedRow(Value[] values, RowContext context, List<RowContext> groupRows) {
    }
}

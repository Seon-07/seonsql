package com.seonsql.engine;

import com.seonsql.catalog.CheckConstraint;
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
import com.seonsql.tx.LockManager.RowLockMode;
import com.seonsql.tx.Snapshot;
import com.seonsql.tx.Transaction;
import com.seonsql.type.ColumnAssignment;
import com.seonsql.type.DataType;
import com.seonsql.type.RowCodec;
import com.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public final class QueryExecutor {
    private static final int MAX_CHECK_TEXT = 8192;
    /** Parsed CHECK text; parsing is pure, so the cache is shared by every database. */
    private static final Map<String, Expr> CHECK_EXPRS = new ConcurrentHashMap<>();

    private final SeonDatabase db;

    public QueryExecutor(SeonDatabase db) {
        this.db = db;
    }

    public QueryResult executeSql(String sql, Transaction tx, List<Value> params) {
        Statement stmt = SqlParser.parse(sql);
        return execute(stmt, tx, params == null ? Collections.emptyList() : params);
    }

    public QueryResult execute(Statement stmt, Transaction tx, List<Value> params) {
        db.beginStatement(tx);
        boolean success = false;
        try {
            QueryResult result = dispatch(stmt, tx, params);
            // virtual tables and catalog reads take no table lock, so a writer poisoned meanwhile could show through
            db.checkNotPoisoned();
            success = true;
            return result;
        } finally {
            db.endStatement(tx, success);
        }
    }

    private QueryResult dispatch(Statement stmt, Transaction tx, List<Value> params) {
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

    public long nextSequenceValue(String seqName) {
        return db.nextSequenceValue(seqName);
    }

    /** @return true when the SELECT or any of its subqueries locks FOR UPDATE */
    private static boolean needsWriter(Statement.SelectStmt s) {
        if (s.forUpdate() || needsWriter(s.where()) || needsWriter(s.having()) || needsWriter(s.limit()) || needsWriter(s.offset())) {
            return true;
        }
        for (Statement.SelectItem item : s.items()) {
            if (needsWriter(item.expr())) {
                return true;
            }
        }
        for (Statement.JoinClause join : s.joins()) {
            if (needsWriter(join.onCondition())) {
                return true;
            }
        }
        if (s.groupBy() != null && s.groupBy().stream().anyMatch(QueryExecutor::needsWriter)) {
            return true;
        }
        return s.orderBy() != null && s.orderBy().stream().anyMatch(o -> needsWriter(o.expr()));
    }

    private static boolean needsWriter(Expr e) {
        return switch (e) {
            case null -> false;
            case Expr.NextValueExpr n -> false;
            case Expr.Binary b -> needsWriter(b.left()) || needsWriter(b.right());
            case Expr.Unary u -> needsWriter(u.expr());
            case Expr.IsNull n -> needsWriter(n.expr());
            case Expr.IsTruth t -> needsWriter(t.expr());
            case Expr.InList in -> needsWriter(in.expr()) || in.values().stream().anyMatch(QueryExecutor::needsWriter);
            case Expr.InSubquery in -> needsWriter(in.expr()) || needsWriter(in.subquery());
            case Expr.ExistsSubquery ex -> needsWriter(ex.subquery());
            case Expr.ScalarSubquery sc -> needsWriter(sc.subquery());
            case Expr.Between b -> needsWriter(b.expr()) || needsWriter(b.low()) || needsWriter(b.high());
            case Expr.Like l -> needsWriter(l.expr()) || needsWriter(l.pattern()) || needsWriter(l.escape());
            case Expr.FunctionCall f -> f.args() != null && f.args().stream().anyMatch(QueryExecutor::needsWriter);
            case Expr.CastExpr c -> needsWriter(c.expr());
            case Expr.CaseExpr c -> needsWriter(c.operand()) || needsWriter(c.elseExpr())
                    || c.whenClauses().stream().anyMatch(w -> needsWriter(w.condition()) || needsWriter(w.result()));
            case Expr.Literal l -> false;
            case Expr.DefaultExpr d -> false;
            case Expr.Parameter p -> false;
            case Expr.ColumnRef c -> false;
        };
    }

    private QueryResult executeCreateTable(Statement.CreateTableStmt stmt, Transaction tx) {
        db.acquireWriteLock(tx, stmt.tableName());
        if (db.getCatalog().hasTable(stmt.tableName())) {
            if (stmt.ifNotExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Table already exists: " + stmt.tableName());
        }
        List<String> constrained = new ArrayList<>(stmt.primaryKeyColumns());
        stmt.uniqueConstraints().forEach(u -> constrained.addAll(u.columns()));
        stmt.foreignKeys().forEach(fk -> constrained.addAll(fk.getColumnNames()));
        for (String col : constrained) {
            if (stmt.columns().stream().noneMatch(c -> c.getName().equalsIgnoreCase(col))) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Constraint references unknown column: " + col);
            }
        }
        Set<String> constraintNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        stmt.foreignKeys().stream().map(ForeignKeyDefinition::getConstraintName).filter(n -> n != null).forEach(constraintNames::add);
        stmt.checks().stream().map(CheckConstraint::name).filter(n -> n != null).forEach(constraintNames::add);
        for (Statement.CreateTableStmt.UniqueKey uq : stmt.uniqueConstraints()) {
            if (uq.name() != null && !constraintNames.add(uq.name())) {
                throw new SeonSqlException(SqlState.DUPLICATE_OBJECT, "Constraint already exists: " + uq.name());
            }
        }
        List<IndexDefinition> indexes = new ArrayList<>();
        int uqCounter = 0;
        for (Statement.CreateTableStmt.UniqueKey uq : stmt.uniqueConstraints()) {
            uqCounter++;
            String name = uq.name();
            if (name == null) {
                while (constraintNames.contains("__uq_tbl_" + uqCounter)) {
                    uqCounter++;
                }
                name = "__uq_tbl_" + uqCounter;
            }
            indexes.add(new IndexDefinition(name, stmt.tableName(), uq.columns(), true));
        }
        List<ForeignKeyDefinition> resolvedFks = new ArrayList<>();
        for (ForeignKeyDefinition fk : stmt.foreignKeys()) {
            ForeignKeyDefinition resolved = resolveForeignKey(fk);
            String refTable = resolved.getReferencedTable();
            if (refTable.equalsIgnoreCase(stmt.tableName())) {
                List<String> pk = stmt.primaryKeyColumns();
                String refCol = resolved.getReferencedColumn();
                String target = refCol == null || refCol.isEmpty()
                        ? (pk.isEmpty() ? stmt.columns().get(0).getName() : pk.get(0))
                        : refCol;
                List<List<String>> keys = new ArrayList<>();
                if (!pk.isEmpty()) {
                    keys.add(pk);
                }
                stmt.uniqueConstraints().forEach(u -> keys.add(u.columns()));
                stmt.columns().stream()
                        .filter(c -> c.isUnique() && !c.isPrimaryKey())
                        .forEach(c -> keys.add(List.of(c.getName())));
                requireUniqueTarget(resolved, refTable, target, pk, keys);
            } else if (db.getCatalog().hasTable(refTable)) {
                requireReferencedKey(resolved, db.getCatalog().getTable(refTable));
            } else {
                // parent does not exist yet: still enforce single-column FK rules now so composite FKs never slip in
                if (!resolved.getReferencedColumns().isEmpty()
                        && resolved.getReferencedColumns().size() != resolved.getColumnNames().size()) {
                    throw new SeonSqlException(SqlState.INVALID_FOREIGN_KEY,
                            "Number of referencing and referenced columns disagree for a foreign key to " + refTable);
                }
                if (resolved.getColumnNames().size() > 1 || resolved.getReferencedColumns().size() > 1) {
                    throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                            "Composite foreign keys are not supported: " + refTable + " ("
                                    + String.join(", ", resolved.getReferencedColumns().isEmpty()
                                            ? resolved.getColumnNames() : resolved.getReferencedColumns()) + ")");
                }
            }
            resolvedFks.add(resolved);
        }
        List<CheckConstraint> checks = new ArrayList<>();
        for (CheckConstraint chk : stmt.checks()) {
            checks.add(prepareCheck(stmt.tableName(), stmt.columns(), checks, chk));
        }
        for (ColumnDefinition col : stmt.columns()) {
            resolveDefaultValue(col);
        }
        TableMetadata meta = new TableMetadata(
                stmt.tableName(),
                stmt.columns(),
                stmt.primaryKeyColumns(),
                resolvedFks,
                indexes,
                checks,
                List.of(),
                0L
        );
        // validate any forward-referenced foreign keys from tables created before this parent
        for (TableMetadata existing : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition incoming : existing.getForeignKeys()) {
                if (incoming.getReferencedTable().equalsIgnoreCase(meta.getTableName())) {
                    String targetCol = incoming.getReferencedColumn();
                    if (targetCol == null || targetCol.isEmpty()) {
                        targetCol = meta.getPrimaryKeyColumns().isEmpty()
                                ? meta.getColumns().get(0).getName()
                                : meta.getPrimaryKeyColumns().get(0);
                    }
                    requireReferencedKey(incoming.withReferencedColumn(targetCol), meta);
                }
            }
        }
        db.beforeCatalogChange(tx, meta.getTableName());
        db.getCatalog().registerTable(meta);
        db.registerTableRuntime(meta);
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropTable(Statement.DropTableStmt stmt, Transaction tx) {
        // as the writer the catalog cannot change under us; then lock parent and children in the readers' (sorted) order
        db.ensureWriter(tx);
        if (!db.getCatalog().hasTable(stmt.tableName())) {
            if (stmt.ifExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Table not found: " + stmt.tableName());
        }
        List<String> children = new ArrayList<>();
        for (TableMetadata other : db.getCatalog().getAllTables()) {
            if (!other.getTableName().equalsIgnoreCase(stmt.tableName())
                    && other.getForeignKeys().stream().anyMatch(fk -> fk.getReferencedTable().equalsIgnoreCase(stmt.tableName()))) {
                children.add(other.getTableName());
            }
        }
        if (!children.isEmpty() && !stmt.cascade()) {
            throw new SeonSqlException(SqlState.DEPENDENT_OBJECTS_EXIST,
                    "Cannot drop table " + stmt.tableName() + " because " + children + " reference it; use CASCADE");
        }
        Set<String> lockOrder = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        lockOrder.add(stmt.tableName());
        lockOrder.addAll(children);
        for (String table : lockOrder) {
            db.acquireWriteLock(tx, table);
        }
        for (String child : children) {
            db.beforeCatalogChange(tx, child);
            db.getCatalog().getTable(child).removeForeignKeysTo(stmt.tableName());
        }
        db.beforeCatalogChange(tx, stmt.tableName());
        db.getCatalog().dropTable(stmt.tableName());
        db.unregisterTableRuntime(stmt.tableName());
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
        db.beforeCatalogChange(tx, meta.getTableName());
        switch (stmt.action()) {
            case ADD_COLUMN -> addColumn(meta, stmt, tx);
            case DROP_COLUMN -> dropColumn(meta, stmt, tx);
            case ALTER_COLUMN_TYPE -> alterColumnType(meta, stmt.addedColumn(), tx);
            case ADD_FOREIGN_KEY -> addForeignKey(meta, stmt.addedForeignKey(), tx);
            case ADD_UNIQUE -> {
                for (String col : stmt.constraintColumns()) {
                    meta.getColumn(col);
                }
                String idxName = stmt.constraintName();
                if (idxName == null || idxName.isBlank()) {
                    int n = meta.getIndexes().size() + 1;
                    while (constraintNameTaken(meta, "__uq_alt_" + n)) {
                        n++;
                    }
                    idxName = "__uq_alt_" + n;
                } else if (constraintNameTaken(meta, idxName)) {
                    throw new SeonSqlException(SqlState.DUPLICATE_OBJECT, "Constraint already exists: " + idxName);
                }
                IndexDefinition def = new IndexDefinition(idxName, meta.getTableName(), stmt.constraintColumns(), true);
                BPlusTree tree = db.buildIndex(meta, def, tx.activeSnapshot());
                meta.addIndex(def);
                db.getIndexesForTable(meta.getTableName()).put(idxName.toLowerCase(), tree);
            }
            case ADD_PRIMARY_KEY -> {
                if (!meta.getPrimaryKeyColumns().isEmpty()) {
                    throw new SeonSqlException(SqlState.INVALID_TABLE_DEFINITION, "Table " + meta.getTableName() + " already has a primary key");
                }
                List<String> pkCols = new ArrayList<>();
                for (String col : stmt.constraintColumns()) {
                    pkCols.add(meta.getColumn(col).getName());
                }
                for (TableHeap.HeapRow hr : db.scanVisible(meta, tx.activeSnapshot())) {
                    Value[] values = RowCodec.decode(hr.data(), meta.getColumns());
                    for (String col : pkCols) {
                        if (values[meta.getColumnIndex(col)].isNull()) {
                            throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "Column " + col + " contains NULL values");
                        }
                    }
                }
                BPlusTree tree = db.buildIndex(meta, new IndexDefinition("__pk", meta.getTableName(), pkCols, true), tx.activeSnapshot());
                Map<String, BPlusTree> trees = db.getIndexesForTable(meta.getTableName());
                for (String col : pkCols) {
                    String uqName = "__uq_" + col.toLowerCase();
                    if (pkCols.size() == 1 || !meta.getColumn(col).isUnique()) {
                        trees.remove(uqName);
                    } else if (!constraintNameTaken(meta, uqName)) {
                        // setPrimaryKey folds UNIQUE into the PK flag; keep it as an explicit key
                        meta.addIndex(new IndexDefinition(uqName, meta.getTableName(), List.of(col), true));
                    }
                }
                meta.setPrimaryKey(pkCols);
                trees.put("__pk", tree);
            }
            case DROP_CONSTRAINT -> {
                String name = stmt.droppedName();
                // __pk and a column UNIQUE's __uq_<col> name live key trees, not catalog constraints
                boolean found = !"__pk".equalsIgnoreCase(name) && constraintNameTaken(meta, name);
                if (!found) {
                    if (stmt.ifColumnExists()) {
                        return QueryResult.ofUpdate(0);
                    }
                    throw new SeonSqlException(SqlState.UNDEFINED_OBJECT, "Constraint not found: " + name + " on " + meta.getTableName());
                }
                boolean isIndex = meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(name));
                requireNoDependentForeignKey(meta, name);
                meta.getForeignKeys().removeIf(fk -> name.equalsIgnoreCase(fk.getConstraintName()));
                meta.removeIndex(name);
                if (isIndex) {
                    db.getIndexesForTable(meta.getTableName()).remove(name.toLowerCase());
                }
                meta.removeCheck(name);
            }
            case ADD_CHECK -> {
                CheckConstraint chk = prepareCheck(meta.getTableName(), meta.getColumns(), meta.getChecks(), stmt.addedCheck());
                validateExistingRows(meta, chk, tx);
                meta.addCheck(chk);
            }
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unsupported ALTER TABLE action: " + stmt.action());
        }
        return QueryResult.ofUpdate(0);
    }

    /** @return true when an index, FK or CHECK of meta already uses name */
    private static boolean constraintNameTaken(TableMetadata meta, String name) {
        return meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(name))
                || meta.getForeignKeys().stream().anyMatch(fk -> name.equalsIgnoreCase(fk.getConstraintName()))
                || meta.getChecks().stream().anyMatch(c -> c.name().equalsIgnoreCase(name));
    }

    /** @return true when a single-column primary key or unique constraint covers column */
    private boolean isUniqueColumn(TableMetadata meta, String column) {
        return db.collectEffectiveIndexes(meta).stream()
                .anyMatch(d -> d.isUnique() && d.getColumns().size() == 1 && d.getColumns().get(0).equalsIgnoreCase(column));
    }

    /**
     * CASCADE is not supported, so a drop that leaves a single-column foreign key without a unique target is refused.
     * @throws SeonSqlException 2BP01 when indexName is the last PK or UNIQUE key on a column a foreign key references
     */
    private void requireNoDependentForeignKey(TableMetadata meta, String indexName) {
        IndexDefinition dropped = meta.getIndexes().stream()
                .filter(i -> i.getName().equalsIgnoreCase(indexName))
                .findFirst()
                .orElse(null);
        if (dropped == null || !dropped.isUnique() || dropped.getColumns().size() != 1) {
            return;
        }
        String column = dropped.getColumns().get(0);
        boolean stillUnique = db.collectEffectiveIndexes(meta).stream()
                .anyMatch(d -> !d.getName().equalsIgnoreCase(indexName) && d.isUnique()
                        && d.getColumns().size() == 1 && d.getColumns().get(0).equalsIgnoreCase(column));
        if (stillUnique) {
            return;
        }
        int columnIdx = meta.getColumnIndex(column);
        for (IncomingKey in : incomingForeignKeys(meta)) {
            if (in.parentIdx() == columnIdx) {
                throw new SeonSqlException(SqlState.DEPENDENT_OBJECTS_EXIST, "Cannot drop " + indexName + " on " + meta.getTableName()
                        + " because foreign key " + in.child().getTableName() + "." + in.childColumn() + " references it");
            }
        }
    }

    /** @throws SeonSqlException 42703 for an unknown referenced column, 42830 when the target is not a PK or UNIQUE key */
    private void requireReferencedKey(ForeignKeyDefinition resolved, TableMetadata parent) {
        List<String> refCols = new ArrayList<>(resolved.getReferencedColumns());
        refCols.add(resolved.getReferencedColumn());
        for (String refCol : refCols) {
            if (parent.getColumnIndex(refCol) < 0) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Referenced column not found: " + parent.getTableName() + "." + refCol);
            }
        }
        List<List<String>> keys = db.collectEffectiveIndexes(parent).stream()
                .filter(IndexDefinition::isUnique)
                .map(IndexDefinition::getColumns)
                .toList();
        requireUniqueTarget(resolved, parent.getTableName(), resolved.getReferencedColumn(), parent.getPrimaryKeyColumns(), keys);
    }

    /**
     * A composite key matches a PK or UNIQUE key by column set, and a valid composite key is then refused.
     * @throws SeonSqlException 42830 on a column count mismatch or when no PK or UNIQUE key has exactly the target columns
     * @throws SeonSqlException 0A000 for a valid composite foreign key
     */
    private static void requireUniqueTarget(ForeignKeyDefinition fk, String refTable, String firstTarget,
                                            List<String> parentPk, List<List<String>> parentKeys) {
        List<String> target;
        if (!fk.getReferencedColumns().isEmpty()) {
            target = fk.getReferencedColumns();
        } else {
            target = fk.getColumnNames().size() == 1 ? List.of(firstTarget) : parentPk;
        }
        if (target.size() != fk.getColumnNames().size()) {
            throw new SeonSqlException(SqlState.INVALID_FOREIGN_KEY,
                    "Number of referencing and referenced columns disagree for a foreign key to " + refTable);
        }
        boolean isKey = parentKeys.stream().anyMatch(k -> k.size() == target.size()
                && k.stream().allMatch(c -> target.stream().anyMatch(c::equalsIgnoreCase)));
        if (!isKey) {
            throw nonUniqueTarget(refTable, String.join(", ", target));
        }
        // the catalog, the checks and the actions know one column pair; partial enforcement would leave orphans
        if (target.size() > 1) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "Composite foreign keys are not supported: " + refTable + " (" + String.join(", ", target) + ")");
        }
    }

    private static SeonSqlException nonUniqueTarget(String table, String column) {
        return new SeonSqlException(SqlState.INVALID_FOREIGN_KEY,
                "There is no primary key or unique constraint on referenced column " + table + "." + column);
    }

    private void addColumn(TableMetadata meta, Statement.AlterTableStmt stmt, Transaction tx) {
        ColumnDefinition col = stmt.addedColumn();
        if (meta.getColumnIndex(col.getName()) >= 0) {
            if (stmt.ifColumnExists()) {
                return;
            }
            throw new SeonSqlException(SqlState.DUPLICATE_COLUMN, "Column already exists: " + col.getName());
        }
        if (col.isPrimaryKey()) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "ADD COLUMN ... PRIMARY KEY is not supported; use ADD PRIMARY KEY");
        }
        Value defaultValue = resolveDefaultValue(col);
        TableHeap heap = db.getTableHeap(meta.getTableName());
        List<TableHeap.HeapRow> rows = db.scanVisible(meta, tx.activeSnapshot());
        if (!rows.isEmpty() && !col.isNullable() && defaultValue.isNull()) {
            throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION,
                    "Column " + col.getName() + " is NOT NULL without a DEFAULT but the table has rows");
        }
        List<ColumnDefinition> withNew = new ArrayList<>(meta.getColumns());
        withNew.add(col);
        CheckConstraint chk = stmt.addedCheck() == null
                ? null
                : prepareCheck(meta.getTableName(), withNew, meta.getChecks(), stmt.addedCheck());
        meta.addColumn(col);
        int newIdx = meta.getColumnIndex(col.getName());
        if (!defaultValue.isNull()) {
            // decode pads the new column with NULL; rewrite every row with the single evaluated default
            for (TableHeap.HeapRow hr : rows) {
                Value[] values = RowCodec.decode(hr.data(), meta.getColumns());
                values[newIdx] = defaultValue;
                heap.update(hr.rid(), RowCodec.encode(values, meta.getColumns()));
            }
        }
        if (!rows.isEmpty()) {
            db.rebuildIndexesForTable(meta);
        }
        if (chk != null) {
            validateExistingRows(meta, chk, tx);
            meta.addCheck(chk);
        }
        if (stmt.addedForeignKey() != null) {
            addForeignKey(meta, stmt.addedForeignKey(), tx);
        }
    }

    /**
     * Only a VARCHAR length can change; types with the same storage (uuid, enum, text) count as VARCHAR.
     * @throws SeonSqlException 0A000 another stored type or precision, 22001 an existing value is too long
     */
    private void alterColumnType(TableMetadata meta, ColumnDefinition requested, Transaction tx) {
        ColumnDefinition old = meta.getColumn(requested.getName());
        boolean isSamePrecision = old.getPrecision() == requested.getPrecision() && old.getScale() == requested.getScale();
        if (old.getType() != requested.getType() || (old.getType() == DataType.DECIMAL && !isSamePrecision)) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "Cannot change the type of column " + meta.getTableName() + "." + old.getName() + " from " + old.getType()
                            + " to " + requested.getType());
        }
        int max = requested.getLength();
        if (max > 0 && (old.getLength() == 0 || max < old.getLength())) {
            int idx = meta.getColumnIndex(old.getName());
            for (TableHeap.HeapRow hr : db.scanVisible(meta, tx.activeSnapshot())) {
                Value v = RowCodec.decode(hr.data(), meta.getColumns())[idx];
                if (!v.isNull() && v.asString().codePointCount(0, v.asString().length()) > max) {
                    throw new SeonSqlException(SqlState.VALUE_TOO_LONG,
                            "An existing value is too long for column " + old.getName() + " VARCHAR(" + max + ")");
                }
            }
        }
        meta.replaceColumn(new ColumnDefinition(old.getName(), old.getType(), old.isNullable(), old.isPrimaryKey(),
                old.isAutoIncrement(), old.isUnique(), old.getDefaultLiteral(), max, requested.getPrecision(), requested.getScale()));
    }

    private void dropColumn(TableMetadata meta, Statement.AlterTableStmt stmt, Transaction tx) {
        String name = stmt.droppedName();
        int dropIdx = meta.getColumnIndex(name);
        if (dropIdx < 0) {
            if (stmt.ifColumnExists()) {
                return;
            }
            throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + name);
        }
        String table = meta.getTableName();
        List<String> dependents = new ArrayList<>();
        if (meta.getPrimaryKeyColumns().stream().anyMatch(name::equalsIgnoreCase)) {
            dependents.add("primary key");
        }
        for (IndexDefinition idx : meta.getIndexes()) {
            if (idx.getColumns().stream().anyMatch(name::equalsIgnoreCase)) {
                dependents.add("index " + idx.getName());
            }
        }
        for (CheckConstraint chk : meta.getChecks()) {
            if (ExprEvaluator.collectColumnRefs(checkExpr(chk.sqlText())).stream().anyMatch(r -> r.columnName().equalsIgnoreCase(name))) {
                dependents.add("check " + chk.name());
            }
        }
        for (TableMetadata other : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition fk : other.getForeignKeys()) {
                boolean ownColumn = other == meta && fk.getColumnName().equalsIgnoreCase(name);
                boolean referenced = fk.getReferencedTable().equalsIgnoreCase(table) && name.equalsIgnoreCase(fk.getReferencedColumn());
                if (ownColumn || referenced) {
                    dependents.add("foreign key " + other.getTableName() + "." + fk.getColumnName());
                }
            }
        }
        if (!dependents.isEmpty()) {
            throw new SeonSqlException(SqlState.DEPENDENT_OBJECTS_EXIST, "Cannot drop column " + name + "; used by " + dependents);
        }
        if (meta.getColumns().size() == 1) {
            throw new SeonSqlException(SqlState.INVALID_TABLE_DEFINITION, "Cannot drop the only column of table " + table);
        }
        TableHeap heap = db.getTableHeap(table);
        List<TableHeap.HeapRow> rows = db.scanVisible(meta, tx.activeSnapshot());
        List<Value[]> decoded = new ArrayList<>(rows.size());
        for (TableHeap.HeapRow hr : rows) {
            decoded.add(RowCodec.decode(hr.data(), meta.getColumns()));
        }
        meta.dropColumn(name);
        for (int i = 0; i < rows.size(); i++) {
            Value[] old = decoded.get(i);
            Value[] kept = new Value[old.length - 1];
            System.arraycopy(old, 0, kept, 0, dropIdx);
            System.arraycopy(old, dropIdx + 1, kept, dropIdx, old.length - dropIdx - 1);
            heap.update(rows.get(i).rid(), RowCodec.encode(kept, meta.getColumns()));
        }
        db.rebuildIndexesForTable(meta);
    }

    private void addForeignKey(TableMetadata meta, ForeignKeyDefinition fk, Transaction tx) {
        if (!db.getCatalog().hasTable(fk.getReferencedTable())) {
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Referenced table not found: " + fk.getReferencedTable());
        }
        ForeignKeyDefinition resolved = resolveForeignKey(fk);
        TableMetadata parent = db.getCatalog().getTable(resolved.getReferencedTable());
        requireReferencedKey(resolved, parent);
        int parentIdx = parent.getColumnIndex(resolved.getReferencedColumn());
        for (String col : fk.getColumnNames()) {
            if (meta.getColumnIndex(col) < 0) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + col);
            }
        }
        int childIdx = meta.getColumnIndex(fk.getColumnName());
        DataType parentType = parent.getColumns().get(parentIdx).getType();
        for (TableHeap.HeapRow hr : db.scanVisible(meta, tx.activeSnapshot())) {
            Value v = RowCodec.decode(hr.data(), meta.getColumns())[childIdx];
            if (!v.isNull() && !existsValueInTable(parent, resolved.getReferencedColumn(), parentIdx, Value.coerce(v, parentType), tx, false)) {
                throw new SeonSqlException(SqlState.FOREIGN_KEY_VIOLATION,
                        "Foreign key violation on " + meta.getTableName() + "." + fk.getColumnName() + " = " + v);
            }
        }
        meta.addForeignKey(resolved);
    }

    private void validateExistingRows(TableMetadata meta, CheckConstraint chk, Transaction tx) {
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta.getTableName(), null, meta.getColumns());
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, List.of());
        for (TableHeap.HeapRow hr : db.scanVisible(meta, tx.activeSnapshot())) {
            validateChecks(meta, List.of(chk), new RowContext(layout, RowCodec.decode(hr.data(), meta.getColumns())), evaluator);
        }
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
        return fk.withReferencedColumn(refCol);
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
        db.beforeCatalogChange(tx, meta.getTableName());
        BPlusTree tree = db.buildIndex(meta, idxDef, tx.activeSnapshot());
        meta.addIndex(idxDef);
        db.getIndexesForTable(meta.getTableName()).put(idxDef.getName().toLowerCase(), tree);
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropIndex(Statement.DropIndexStmt stmt, Transaction tx) {
        // a rollback of the writer we wait for replaces every TableMetadata, so look up only once we are the writer
        db.ensureWriter(tx);
        for (TableMetadata found : db.getCatalog().getAllTables()) {
            if (found.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(stmt.indexName()))) {
                db.acquireWriteLock(tx, found.getTableName());
                TableMetadata meta = db.getCatalog().getTable(found.getTableName());
                requireNoDependentForeignKey(meta, stmt.indexName());
                db.beforeCatalogChange(tx, meta.getTableName());
                meta.removeIndex(stmt.indexName());
                db.getIndexesForTable(meta.getTableName()).remove(stmt.indexName().toLowerCase());
                return QueryResult.ofUpdate(0);
            }
        }
        if (stmt.ifExists()) {
            return QueryResult.ofUpdate(0);
        }
        throw new SeonSqlException(SqlState.INDEX_NOT_FOUND, "Index not found: " + stmt.indexName());
    }

    private QueryResult executeCreateSequence(Statement.CreateSequenceStmt stmt, Transaction tx) {
        db.beforeCatalogChange(tx, null);
        db.getCatalog().createSequence(stmt.sequenceName(), stmt.startWith(), stmt.incrementBy(), stmt.ifNotExists());
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropSequence(Statement.DropSequenceStmt stmt, Transaction tx) {
        db.beforeCatalogChange(tx, null);
        db.getCatalog().dropSequence(stmt.sequenceName(), stmt.ifExists());
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeInsert(Statement.InsertStmt stmt, Transaction tx, List<Value> params) {
        db.ensureDmlWriter(tx);
        db.acquireStatementReadLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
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
        List<Value[]> inserted = new ArrayList<>();
        int insertedCount = 0;
        RowContext.SchemaLayout checkLayout = new RowContext.SchemaLayout();
        checkLayout.addTable(meta.getTableName(), null, tableCols);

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
                    rowValues[colIdx] = ColumnAssignment.assign(evaluator.eval(expr, null), tableCols.get(colIdx));
                    provided[colIdx] = true;
                }
            }

            for (int i = 0; i < tableCols.size(); i++) {
                ColumnDefinition col = tableCols.get(i);
                if (!provided[i] || (col.isAutoIncrement() && (rowValues[i] == null || rowValues[i].isNull()))) {
                    if (col.isAutoIncrement()) {
                        long prev = meta.getAutoIncrementCounter();
                        long nextId = meta.nextAutoIncrement();
                        db.recordAutoIncrementAdvance(tx, meta, prev, meta.getAutoIncrementCounter());
                        Value idVal = col.getType() == DataType.INT ? Value.ofInt(toIntIdentity(nextId)) : Value.ofBigInt(nextId);
                        rowValues[i] = idVal;
                        generatedKeys.add(idVal);
                    } else if (col.getDefaultLiteral() != null) {
                        rowValues[i] = resolveDefaultValue(col);
                    } else {
                        rowValues[i] = Value.ofNull(col.getType());
                    }
                } else if (col.isAutoIncrement() && !rowValues[i].isNull()) {
                    long prev = meta.getAutoIncrementCounter();
                    long explicit = rowValues[i].asLong();
                    meta.advanceAutoIncrement(explicit);
                    if (meta.getAutoIncrementCounter() != prev) {
                        db.recordAutoIncrementAdvance(tx, meta, prev, meta.getAutoIncrementCounter());
                    }
                    generatedKeys.add(rowValues[i]);
                }

                if (!col.isNullable() && (rowValues[i] == null || rowValues[i].isNull())) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
            }

            validateChecks(meta, meta.getChecks(), new RowContext(checkLayout, rowValues), evaluator);
            validateForeignKeys(meta, rowValues, null, FkScope.OTHER_TABLES, tx);

            db.insertRow(tx, meta, rowValues);
            inserted.add(rowValues);
            insertedCount++;
        }
        // a row may reference itself or a later row of the same statement
        for (Value[] row : inserted) {
            validateForeignKeys(meta, row, null, FkScope.SELF, tx);
        }

        return QueryResult.ofUpdate(insertedCount, generatedKeys);
    }

    private record ActionReach(TableMetadata table, boolean isDelete) {
    }

    /**
     * Acquires shared table locks on the target table and every table its ON DELETE / ON UPDATE actions can touch,
     * keeping DDL out while allowing concurrent DML writers to operate under row-level locks.
     */
    private void acquireDmlSharedTableLocks(Transaction tx, String tableName, boolean isDelete) {
        db.ensureDmlWriter(tx);
        Set<String> lockOrder = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        lockOrder.add(tableName);
        if (db.getCatalog().hasTable(tableName)) {
            Set<String> seen = new HashSet<>();
            Deque<ActionReach> work = new ArrayDeque<>();
            work.add(new ActionReach(db.getCatalog().getTable(tableName), isDelete));
            while (!work.isEmpty()) {
                ActionReach reach = work.poll();
                if (!seen.add((reach.isDelete() ? "d:" : "u:") + reach.table().getTableName().toLowerCase())) {
                    continue;
                }
                for (IncomingKey in : incomingForeignKeys(reach.table())) {
                    ForeignKeyDefinition.Action action = reach.isDelete() ? in.onDelete() : in.onUpdate();
                    if (action.modifiesChildren()) {
                        lockOrder.add(in.child().getTableName());
                        work.add(new ActionReach(in.child(), reach.isDelete() && action == ForeignKeyDefinition.Action.CASCADE));
                    }
                }
            }
        }
        for (String table : lockOrder) {
            db.acquireStatementReadLock(tx, table);
        }
    }

    private QueryResult executeUpdate(Statement.UpdateStmt stmt, Transaction tx, List<Value> params) {
        acquireDmlSharedTableLocks(tx, stmt.tableName(), false);
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        List<ColumnDefinition> cols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta.getTableName(), stmt.alias(), cols);
        // CHECK text qualifies columns by the table name, which the statement alias hides
        RowContext.SchemaLayout checkLayout = new RowContext.SchemaLayout();
        checkLayout.addTable(meta.getTableName(), null, cols);

        List<LocatedRow> candidates = fetchCandidates(meta, tx, layout, stmt.where(), evaluator);
        // Phase 1: evaluate WHERE against the pre-statement snapshot, acquire row locks (following RC update chains / RR conflict check),
        // and evaluate all SET expressions before any mutation is applied
        List<PendingUpdate> planned = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        for (LocatedRow lr : candidates) {
            RowContext ctx = new RowContext(layout, lr.values);
            if (stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                continue;
            }
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, lr.rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                continue;
            }
            Value[] currentValues = locked.rid().equals(lr.rid)
                    ? lr.values
                    : RowCodec.decode(locked.rowBytes(), cols);
            RowContext evalCtx = new RowContext(layout, currentValues);
            if (!locked.rid().equals(lr.rid) && stmt.where() != null && !evaluator.evalBoolean(stmt.where(), evalCtx)) {
                continue;
            }
            Value[] newValues = Arrays.copyOf(currentValues, currentValues.length);
            for (Statement.SetClause sc : stmt.assignments()) {
                int colIdx = meta.getColumnIndex(sc.columnName());
                if (colIdx < 0) {
                    throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + sc.columnName());
                }
                ColumnDefinition col = cols.get(colIdx);
                Value v = sc.value() instanceof Expr.DefaultExpr
                        ? resolveDefaultValue(col)
                        : ColumnAssignment.assign(evaluator.eval(sc.value(), evalCtx), col);
                if (!col.isNullable() && v.isNull()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
                newValues[colIdx] = v;
            }
            planned.add(new PendingUpdate(new LocatedRow(locked.rid(), locked.rowBytes(), currentValues), newValues));
        }

        // Phase 2: apply all validated updates and referential actions
        int updatedCount = 0;
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        for (PendingUpdate pu : planned) {
            LocatedRow lr = pu.row();
            Value[] newValues = pu.newValues();
            validateChecks(meta, meta.getChecks(), new RowContext(checkLayout, newValues), evaluator);
            validateForeignKeys(meta, newValues, lr.values, FkScope.OTHER_TABLES, tx);

            RecordId newRid = db.updateRow(tx, meta, lr.rid, lr.rawBytes, newValues);
            refs.checkSelfReferenceAtEnd(meta, newRid, lr.values, newValues);
            refs.updated(meta, lr.values, newValues, newRid);
            updatedCount++;
        }
        refs.run();

        return QueryResult.ofUpdate(updatedCount);
    }

    private QueryResult executeDelete(Statement.DeleteStmt stmt, Transaction tx, List<Value> params) {
        acquireDmlSharedTableLocks(tx, stmt.tableName(), true);
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        List<ColumnDefinition> cols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta.getTableName(), stmt.alias(), cols);

        List<LocatedRow> candidates = fetchCandidates(meta, tx, layout, stmt.where(), evaluator);
        // Phase 1: evaluate WHERE against the pre-statement snapshot and acquire row locks
        List<LocatedRow> matched = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        for (LocatedRow lr : candidates) {
            RowContext ctx = new RowContext(layout, lr.values);
            if (stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                continue;
            }
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, lr.rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                continue;
            }
            Value[] currentValues = locked.rid().equals(lr.rid)
                    ? lr.values
                    : RowCodec.decode(locked.rowBytes(), cols);
            if (!locked.rid().equals(lr.rid) && stmt.where() != null
                    && !evaluator.evalBoolean(stmt.where(), new RowContext(layout, currentValues))) {
                continue;
            }
            matched.add(new LocatedRow(locked.rid(), locked.rowBytes(), currentValues));
        }

        // Phase 2: apply deletions and referential actions
        int deletedCount = 0;
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        for (LocatedRow lr : matched) {
            db.deleteRow(tx, meta, lr.rid, lr.rawBytes);
            refs.deleted(meta, lr.values, lr.rid);
            deletedCount++;
        }
        refs.run();

        return QueryResult.ofUpdate(deletedCount);
    }

    private record RowChange(TableMetadata table, Value[] oldRow, Value[] newRow) {
    }

    /** @param key parent key value; isStrict = RESTRICT, which fails even when the parent key exists again */
    private record PendingCheck(TableMetadata parent, IncomingKey in, Value key, boolean isDelete, boolean isStrict) {
    }

    /**
     * Referential actions of one DML statement: actions run in rounds after the target rows change,
     * RESTRICT / NO ACTION references are verified against the end-of-statement state.
     */
    private final class ReferentialWork {
        private final Transaction tx;
        private final ExprEvaluator evaluator;
        private final Map<String, List<IncomingKey>> incomingByTable = new HashMap<>();
        private final Map<String, RowContext.SchemaLayout> checkLayouts = new HashMap<>();
        // cells rewritten in this statement are not rewritten again, which ends ON UPDATE key cycles
        private final Map<String, Map<RecordId, Set<Integer>>> rewritten = new HashMap<>();
        private final List<PendingCheck> checks = new ArrayList<>();
        // a key a row got from this statement may point at a row the statement changes later, as in INSERT
        private final Map<String, Map<RecordId, List<RowChange>>> selfChecks = new HashMap<>();
        private List<RowChange> pending = new ArrayList<>();

        ReferentialWork(Transaction tx, ExprEvaluator evaluator) {
            this.tx = tx;
            this.evaluator = evaluator;
        }

        void deleted(TableMetadata meta, Value[] oldRow, RecordId rid) {
            if (!incoming(meta).isEmpty()) {
                pending.add(new RowChange(meta, oldRow, null));
            }
            Map<RecordId, Set<Integer>> cells = rewritten.get(meta.getTableName().toLowerCase());
            if (cells != null) {
                cells.remove(rid);
            }
            Map<RecordId, List<RowChange>> tableSelfChecks = selfChecks.get(meta.getTableName().toLowerCase());
            if (tableSelfChecks != null) {
                tableSelfChecks.remove(rid);
            }
        }

        void checkSelfReferenceAtEnd(TableMetadata meta, RecordId rid, Value[] oldRow, Value[] newRow) {
            boolean isSelfReferencing = meta.getForeignKeys().stream()
                    .anyMatch(fk -> fk.getReferencedTable().equalsIgnoreCase(meta.getTableName()));
            if (isSelfReferencing) {
                selfChecks.computeIfAbsent(meta.getTableName().toLowerCase(), k -> new HashMap<>())
                        .computeIfAbsent(rid, k -> new ArrayList<>())
                        .add(new RowChange(meta, oldRow, newRow));
            }
        }

        void updated(TableMetadata meta, Value[] oldRow, Value[] newRow, RecordId newRid) {
            if (incoming(meta).isEmpty()) {
                return;
            }
            pending.add(new RowChange(meta, oldRow, newRow));
            Set<Integer> cells = rewritten.computeIfAbsent(meta.getTableName().toLowerCase(), k -> new HashMap<>())
                    .computeIfAbsent(newRid, k -> new HashSet<>());
            for (int i = 0; i < newRow.length; i++) {
                boolean isSame = oldRow[i].isNull() ? newRow[i].isNull() : !newRow[i].isNull() && oldRow[i].compareTo(newRow[i]) == 0;
                if (!isSame) {
                    cells.add(i);
                }
            }
        }

        void run() {
            while (!pending.isEmpty()) {
                Map<String, List<RowChange>> round = new LinkedHashMap<>();
                for (RowChange c : pending) {
                    round.computeIfAbsent(c.table().getTableName().toLowerCase(), k -> new ArrayList<>()).add(c);
                }
                pending = new ArrayList<>();
                for (List<RowChange> changes : round.values()) {
                    TableMetadata parent = changes.get(0).table();
                    for (IncomingKey in : incoming(parent)) {
                        apply(parent, in, changes);
                    }
                }
            }
            for (Map<RecordId, List<RowChange>> tableSelfChecks : selfChecks.values()) {
                for (List<RowChange> changes : tableSelfChecks.values()) {
                    for (RowChange c : changes) {
                        validateForeignKeys(c.table(), c.newRow(), c.oldRow(), FkScope.SELF, tx);
                    }
                }
            }
            Map<IncomingKey, Predicate<Value>> lookups = new HashMap<>();
            for (PendingCheck pc : checks) {
                IncomingKey in = pc.in();
                if (!lookups.computeIfAbsent(in, k -> childKeyLookup(k, tx)).test(Value.coerce(pc.key(), in.childType()))) {
                    continue;
                }
                String parentCol = pc.parent().getColumns().get(in.parentIdx()).getName();
                if (!pc.isStrict()
                        && existsValueInTable(pc.parent(), parentCol, in.parentIdx(), pc.key(), tx, false)) {
                    continue;
                }
                throw new SeonSqlException(SqlState.FOREIGN_KEY_VIOLATION, pc.isDelete()
                        ? "Cannot delete referenced row in " + pc.parent().getTableName() + " referenced by " + in.child().getTableName()
                        : "Cannot update key " + pc.key() + " of " + pc.parent().getTableName() + " referenced by "
                                + in.child().getTableName());
            }
        }

        private List<IncomingKey> incoming(TableMetadata meta) {
            return incomingByTable.computeIfAbsent(meta.getTableName().toLowerCase(), k -> incomingForeignKeys(meta));
        }

        private void apply(TableMetadata parent, IncomingKey in, List<RowChange> changes) {
            Set<Value> deletedKeys = new HashSet<>();
            Map<Value, Value> movedKeys = new HashMap<>();
            Set<Value> parentKeys = null;
            for (RowChange c : changes) {
                Value oldKey = c.oldRow()[in.parentIdx()];
                boolean isDelete = c.newRow() == null;
                Value newKey = isDelete ? null : c.newRow()[in.parentIdx()];
                if (oldKey.isNull() || (newKey != null && !newKey.isNull() && oldKey.compareTo(newKey) == 0)) {
                    continue;
                }
                if (!in.isParentUnique()) {
                    if (parentKeys == null) {
                        parentKeys = new HashSet<>();
                        for (TableHeap.HeapRow hr : db.scanVisible(parent, tx.activeSnapshot())) {
                            Value v = RowCodec.decode(hr.data(), parent.getColumns())[in.parentIdx()];
                            if (!v.isNull()) {
                                parentKeys.add(v);
                            }
                        }
                    }
                    if (parentKeys.contains(oldKey)) {
                        // another parent row still carries the key, so its children keep a valid reference
                        checks.add(new PendingCheck(parent, in, oldKey, isDelete, false));
                        continue;
                    }
                }
                ForeignKeyDefinition.Action action = isDelete ? in.onDelete() : in.onUpdate();
                Value childKey = Value.coerce(oldKey, in.childType());
                if (!action.modifiesChildren()) {
                    checks.add(new PendingCheck(parent, in, oldKey, isDelete, action == ForeignKeyDefinition.Action.RESTRICT));
                } else if (isDelete) {
                    deletedKeys.add(childKey);
                } else {
                    movedKeys.putIfAbsent(childKey, newKey);
                }
            }
            if (deletedKeys.isEmpty() && movedKeys.isEmpty()) {
                return;
            }
            TableMetadata child = in.child();
            db.acquireStatementReadLock(tx, child.getTableName());
            List<ColumnDefinition> cols = child.getColumns();
            ColumnDefinition col = cols.get(in.childIdx());
            Map<RecordId, Set<Integer>> childCells = rewritten.computeIfAbsent(child.getTableName().toLowerCase(), k -> new HashMap<>());
            List<TableHeap.HeapRow> childRows;
            Snapshot freshChildSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
            try {
                childRows = db.scanVisible(child, freshChildSnap);
            } finally {
                db.getTransactionManager().releaseSnapshot(freshChildSnap);
            }
            for (TableHeap.HeapRow hr : childRows) {
                Value[] row = RowCodec.decode(hr.data(), cols);
                Value key = row[in.childIdx()];
                boolean isDelete = deletedKeys.contains(key);
                if (key.isNull() || (!isDelete && !movedKeys.containsKey(key))) {
                    continue;
                }
                SeonDatabase.LockedRow lockedChild = db.lockAndResolveForWrite(tx, child, hr.rid());
                if (lockedChild == null) {
                    continue;
                }
                row = RowCodec.decode(lockedChild.rowBytes(), cols);
                key = row[in.childIdx()];
                isDelete = deletedKeys.contains(key);
                if (key.isNull() || (!isDelete && !movedKeys.containsKey(key))) {
                    continue;
                }
                RecordId childRid = lockedChild.rid();
                ForeignKeyDefinition.Action action = isDelete ? in.onDelete() : in.onUpdate();
                if (isDelete && action == ForeignKeyDefinition.Action.CASCADE) {
                    db.deleteRow(tx, child, childRid, lockedChild.rowBytes());
                    deleted(child, row, childRid);
                    continue;
                }
                Set<Integer> cells = childCells.remove(childRid);
                if (cells != null && cells.contains(in.childIdx())) {
                    childCells.put(childRid, cells);
                    // a cell is rewritten once per statement, so the reference it kept must resolve at statement end
                    checks.add(new PendingCheck(parent, in, key, isDelete, false));
                    continue;
                }
                Value[] newRow = Arrays.copyOf(row, row.length);
                newRow[in.childIdx()] = switch (action) {
                    case CASCADE -> ColumnAssignment.assign(movedKeys.get(key), col);
                    case SET_NULL -> Value.ofNull(col.getType());
                    default -> resolveDefaultValue(col);
                };
                if (!col.isNullable() && newRow[in.childIdx()].isNull()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName()
                            + " (ON " + (isDelete ? "DELETE " : "UPDATE ") + action.name().replace('_', ' ') + ")");
                }
                validateChecks(child, child.getChecks(), new RowContext(checkLayout(child), newRow), evaluator);
                validateForeignKeys(child, newRow, row, FkScope.OTHER_TABLES, tx);
                if (!newRow[in.childIdx()].isNull() && newRow[in.childIdx()].compareTo(key) == 0) {
                    // SET DEFAULT kept the removed key, so the reference must still resolve at statement end
                    checks.add(new PendingCheck(parent, in, key, isDelete, false));
                }
                RecordId newRid = db.updateRow(tx, child, childRid, lockedChild.rowBytes(), newRow);
                Map<RecordId, List<RowChange>> tableSelfChecks = selfChecks.get(child.getTableName().toLowerCase());
                List<RowChange> earlierChecks = tableSelfChecks == null ? null : tableSelfChecks.remove(childRid);
                if (earlierChecks != null) {
                    tableSelfChecks.put(newRid, earlierChecks);
                }
                checkSelfReferenceAtEnd(child, newRid, row, newRow);
                cells = cells == null ? new HashSet<>() : cells;
                cells.add(in.childIdx());
                childCells.put(newRid, cells);
                if (!incoming(child).isEmpty()) {
                    pending.add(new RowChange(child, row, newRow));
                }
            }
        }

        private RowContext.SchemaLayout checkLayout(TableMetadata meta) {
            return checkLayouts.computeIfAbsent(meta.getTableName().toLowerCase(), k -> {
                RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
                layout.addTable(meta.getTableName(), null, meta.getColumns());
                return layout;
            });
        }
    }

    /** @return membership test for the child FK column; an unindexed child is scanned once per statement */
    private Predicate<Value> childKeyLookup(IncomingKey in, Transaction tx) {
        db.acquireStatementReadLock(tx, in.child().getTableName());
        boolean indexed = db.collectEffectiveIndexes(in.child()).stream()
                .anyMatch(d -> d.getColumns().size() == 1 && d.getColumns().get(0).equalsIgnoreCase(in.childColumn()));
        if (indexed) {
            return v -> existsValueInTable(in.child(), in.childColumn(), in.childIdx(), v, tx, false);
        }
        Set<Value> values = new HashSet<>();
        Snapshot freshSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
        try {
            for (TableHeap.HeapRow hr : db.scanVisible(in.child(), freshSnap)) {
                Value v = RowCodec.decode(hr.data(), in.child().getColumns())[in.childIdx()];
                if (!v.isNull()) {
                    values.add(v);
                }
            }
        } finally {
            db.getTransactionManager().releaseSnapshot(freshSnap);
        }
        return values::contains;
    }

    public QueryResult executeSelect(Statement.SelectStmt stmt, Transaction tx, List<Value> params) {
        return executeSelect(stmt, tx, params, null, new ExprEvaluator.StatementCache(), false);
    }

    /**
     * @param boundary RowContext.boundary of the enclosing row for a subquery, null for a top-level SELECT;
     *                 every row context built here chains to it so outer columns resolve after local ones
     * @param isExistsOnly the caller only tests for emptiness (EXISTS), so scanning may stop at the first match
     */
    QueryResult executeSelect(
            Statement.SelectStmt stmt,
            Transaction tx,
            List<Value> params,
            RowContext boundary,
            ExprEvaluator.StatementCache subqueryCache,
            boolean isExistsOnly
    ) {
        if (tx != null && !tx.isWriter() && needsWriter(stmt)) {
            db.ensureDmlWriter(tx);
        }
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params, boundary, subqueryCache);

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

        // MVCC: both plain SELECT and SELECT FOR UPDATE take shared table locks (keeping DDL out);
        // SELECT FOR UPDATE acquires row-level EXCLUSIVE locks on the matching rows below.
        for (String tn : tableNamesToLock) {
            db.acquireStatementReadLock(tx, tn);
        }

        TableMetadata baseMeta = db.getCatalog().getTable(stmt.from().tableName());
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(baseMeta.getTableName(), stmt.from().alias(), baseMeta.getColumns());

        boolean hasAggregate = !stmt.groupBy().isEmpty()
                || stmt.having() != null
                || stmt.items().stream().anyMatch(it -> !it.allColumns() && ExprEvaluator.containsAggregate(it.expr()));
        // DISTINCT and ORDER BY never empty a non-empty result; aggregates, LIMIT and OFFSET can
        boolean isFirstMatchEnough = isExistsOnly && !hasAggregate && stmt.limit() == null && stmt.offset() == null;
        List<RowContext> filtered = new ArrayList<>();

        if (stmt.joins().isEmpty()) {
            List<LocatedRow> candidates = fetchCandidates(baseMeta, tx, layout, stmt.where(), evaluator);
            Set<RecordId> lockedTips = stmt.forUpdate() ? new HashSet<>() : null;
            for (LocatedRow lr : candidates) {
                RowContext ctx = new RowContext(layout, lr.values, boundary);
                if (stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                    continue;
                }
                if (stmt.forUpdate()) {
                    SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, baseMeta, lr.rid);
                    if (locked == null || !lockedTips.add(locked.rid())) {
                        continue;
                    }
                    Value[] latestVals = locked.rid().equals(lr.rid)
                            ? lr.values
                            : RowCodec.decode(locked.rowBytes(), baseMeta.getColumns());
                    ctx = new RowContext(layout, latestVals, boundary);
                    if (!locked.rid().equals(lr.rid) && stmt.where() != null && !evaluator.evalBoolean(stmt.where(), ctx)) {
                        continue;
                    }
                }
                filtered.add(ctx);
                if (isFirstMatchEnough) {
                    break;
                }
            }
        } else {
            Snapshot snap = tx.activeSnapshot();
            List<TableHeap.HeapRow> baseScan = db.scanVisible(baseMeta, snap);
            db.recordFullScan();
            List<Value[]> workingRows = new ArrayList<>(baseScan.size());
            List<RecordId> baseRids = stmt.forUpdate() ? new ArrayList<>(baseScan.size()) : null;
            for (TableHeap.HeapRow hr : baseScan) {
                if (stmt.forUpdate()) {
                    SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, baseMeta, hr.rid());
                    if (locked == null) {
                        continue;
                    }
                    workingRows.add(RowCodec.decode(locked.rowBytes(), baseMeta.getColumns()));
                    baseRids.add(locked.rid());
                } else {
                    workingRows.add(RowCodec.decode(hr.data(), baseMeta.getColumns()));
                }
            }
            for (Statement.JoinClause jc : stmt.joins()) {
                workingRows = executeJoin(layout, workingRows, jc, evaluator, tx, stmt.forUpdate());
            }
            for (Value[] rowVals : workingRows) {
                RowContext ctx = new RowContext(layout, rowVals, boundary);
                if (stmt.where() == null || evaluator.evalBoolean(stmt.where(), ctx)) {
                    filtered.add(ctx);
                    if (isFirstMatchEnough) {
                        break;
                    }
                }
            }
        }


        List<Statement.SelectItem> expandedItems = expandSelectItems(stmt.items(), layout);
        List<QueryResult.ResultColumn> resultColumns = buildResultColumns(expandedItems, layout, boundary);

        List<ProjectedRow> projected;
        if (hasAggregate) {
            projected = executeAggregation(stmt, expandedItems, layout, filtered, evaluator);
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
            for (Statement.OrderByItem item : stmt.orderBy()) {
                Long position = orderByPosition(item.expr());
                if (position != null && (position < 1 || position > expandedItems.size())) {
                    throw new SeonSqlException(SqlState.SYNTAX_ERROR, "ORDER BY position " + position + " is not in select list");
                }
            }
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

        Integer offsetBound = stmt.offset() == null ? null : rowBound(evaluator.eval(stmt.offset(), null));
        int offsetVal = offsetBound == null ? 0 : offsetBound;
        Integer limitVal = stmt.limit() == null ? null : rowBound(evaluator.eval(stmt.limit(), null));

        if (offsetVal > 0 || limitVal != null) {
            int fromIdx = Math.min(offsetVal, finalRows.size());
            int toIdx = limitVal == null ? finalRows.size() : (int) Math.min(finalRows.size(), (long) fromIdx + limitVal);
            finalRows = new ArrayList<>(finalRows.subList(fromIdx, toIdx));
        }

        return QueryResult.ofResultSet(resultColumns, finalRows);
    }

    /** @return LIMIT/OFFSET clamped to [0, Integer.MAX_VALUE] (no result list is longer), null for NULL */
    private static Integer rowBound(Value v) {
        if (v.isNull()) {
            return null;
        }
        BigDecimal bd = v.asBigDecimal();
        if (bd.signum() <= 0) {
            return 0;
        }
        if (bd.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) >= 0) {
            return Integer.MAX_VALUE;
        }
        return bd.setScale(0, RoundingMode.HALF_UP).intValue();
    }

    private List<Value[]> executeJoin(
            RowContext.SchemaLayout layout,
            List<Value[]> leftRows,
            Statement.JoinClause jc,
            ExprEvaluator evaluator,
            Transaction tx,
            boolean forUpdate
    ) {
        TableMetadata rightMeta = db.getCatalog().getTable(jc.table().tableName());
        List<ColumnDefinition> rightCols = rightMeta.getColumns();
        int leftWidth = layout.size();
        layout.addTable(rightMeta.getTableName(), jc.table().alias(), rightCols);
        int rightWidth = rightCols.size();

        List<TableHeap.HeapRow> rightScan = db.scanVisible(rightMeta, tx.activeSnapshot());
        List<Value[]> rightRows = new ArrayList<>(rightScan.size());
        for (TableHeap.HeapRow hr : rightScan) {
            if (forUpdate) {
                SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, rightMeta, hr.rid());
                if (locked != null) {
                    rightRows.add(RowCodec.decode(locked.rowBytes(), rightCols));
                }
            } else {
                rightRows.add(RowCodec.decode(hr.data(), rightCols));
            }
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
                    if (jc.onCondition() == null || evaluator.evalBoolean(jc.onCondition(), new RowContext(layout, combined, evaluator.scope()))) {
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
                        || evaluator.evalBoolean(jc.onCondition(), new RowContext(layout, combined, evaluator.scope()))) {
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
                    if (evaluator.evalBoolean(fullOnCondition, new RowContext(layout, combined, evaluator.scope()))) {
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
                int lIdx = layout.tryResolve(lref.qualifier(), lref.columnName());
                int rIdx = layout.tryResolve(rref.qualifier(), rref.columnName());
                if (lIdx < 0 || rIdx < 0) {
                    // an enclosing query's column (or an unknown one, which the nested loop reports)
                    return null;
                }
                if (!Value.sameFamily(layout.getSlots().get(lIdx).type(), layout.getSlots().get(rIdx).type())) {
                    // mixed families never hash-match (e.g. VARCHAR vs INT); compareTo in a nested loop still converts
                    return null;
                }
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
            RowContext.SchemaLayout layout,
            List<RowContext> filtered,
            ExprEvaluator evaluator
    ) {
        Map<List<Value>, List<RowContext>> groups = new LinkedHashMap<>();
        if (stmt.groupBy().isEmpty()) {
            groups.put(List.of(), filtered);
        } else {
            List<Expr> groupExprs = new ArrayList<>(stmt.groupBy().size());
            for (Expr gExpr : stmt.groupBy()) {
                Long position = orderByPosition(gExpr);
                if (position == null) {
                    List<Expr> aliased = List.of();
                    // a bare name is a column of this query, then a SELECT alias, then a column of the outer query
                    if (gExpr instanceof Expr.ColumnRef ref && ref.qualifier() == null
                            && layout.tryResolve(null, ref.columnName()) < 0) {
                        aliased = expandedItems.stream().filter(item -> ref.columnName().equalsIgnoreCase(item.alias()))
                                .map(Statement.SelectItem::expr).distinct().toList();
                        if (aliased.size() > 1) {
                            throw new SeonSqlException(SqlState.AMBIGUOUS_COLUMN,
                                    "GROUP BY " + ref.columnName() + " names more than one select item");
                        }
                        if (!aliased.isEmpty() && ExprEvaluator.containsAggregate(aliased.get(0))) {
                            throw new SeonSqlException(SqlState.GROUPING_ERROR,
                                    "GROUP BY " + ref.columnName() + " refers to an aggregate");
                        }
                    }
                    groupExprs.add(aliased.isEmpty() ? gExpr : aliased.get(0));
                    continue;
                }
                if (position < 1 || position > expandedItems.size()) {
                    throw new SeonSqlException(SqlState.SYNTAX_ERROR, "GROUP BY position " + position + " is not in select list");
                }
                Expr item = expandedItems.get((int) (position - 1)).expr();
                if (ExprEvaluator.containsAggregate(item)) {
                    throw new SeonSqlException(SqlState.GROUPING_ERROR, "GROUP BY position " + position + " refers to an aggregate");
                }
                groupExprs.add(item);
            }
            for (RowContext ctx : filtered) {
                List<Value> gKey = new ArrayList<>(groupExprs.size());
                for (Expr gExpr : groupExprs) {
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
        Long position = orderByPosition(expr);
        if (position != null) {
            return pr.values[(int) (position - 1)];
        }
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

    /** @return the 1-based select-list position for an INT/BIGINT literal sort key, else null */
    private static Long orderByPosition(Expr expr) {
        if (expr instanceof Expr.Literal lit
                && (lit.value().getType() == DataType.INT || lit.value().getType() == DataType.BIGINT)
                && !lit.value().isNull()) {
            return lit.value().asLong();
        }
        return null;
    }

    private List<Statement.SelectItem> expandSelectItems(List<Statement.SelectItem> items, RowContext.SchemaLayout layout) {
        List<Statement.SelectItem> expanded = new ArrayList<>();
        for (Statement.SelectItem item : items) {
            if (item.allColumns()) {
                List<RowContext.ColumnSlot> slots = layout.getSlotsForQualifier(item.tableQualifier());
                if (slots.isEmpty() && item.tableQualifier() != null) {
                    throw new SeonSqlException(SqlState.TABLE_NOT_FOUND,
                            "Missing FROM-clause entry for table: " + item.tableQualifier());
                }
                for (RowContext.ColumnSlot slot : slots) {
                    String qual = slot.alias() != null ? slot.alias() : slot.tableName();
                    expanded.add(new Statement.SelectItem(new Expr.ColumnRef(qual, slot.columnName()), slot.columnName(), false, null));
                }
            } else {
                expanded.add(item);
            }
        }
        return expanded;
    }

    private List<QueryResult.ResultColumn> buildResultColumns(
            List<Statement.SelectItem> items,
            RowContext.SchemaLayout layout,
            RowContext boundary
    ) {
        List<QueryResult.ResultColumn> cols = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Statement.SelectItem item = items.get(i);
            Expr expr = item.expr();
            boolean outerColumn = expr instanceof Expr.ColumnRef ref
                    && layout.tryResolve(ref.qualifier(), ref.columnName()) < 0
                    && boundary != null && boundary.canResolve(ref.qualifier(), ref.columnName());
            if (expr instanceof Expr.ColumnRef ref && !outerColumn) {
                int idx = layout.resolve(ref.qualifier(), ref.columnName());
                RowContext.ColumnSlot slot = layout.getSlots().get(idx);
                String label = item.alias() != null ? item.alias() : slot.columnName();
                cols.add(new QueryResult.ResultColumn(slot.tableName(), slot.columnName(), label, slot.type(), slot.nullable()));
            } else {
                String label = item.alias() != null ? item.alias() : inferLabel(expr, i);
                DataType type = inferExprType(expr, layout);
                cols.add(new QueryResult.ResultColumn("", label, label, type, true));
            }
        }
        return cols;
    }

    private DataType inferExprType(Expr expr, RowContext.SchemaLayout layout) {
        if (expr instanceof Expr.ColumnRef ref) {
            int idx = layout.tryResolve(ref.qualifier(), ref.columnName());
            return idx < 0 ? DataType.VARCHAR : layout.getSlots().get(idx).type();
        }
        if (expr instanceof Expr.CaseExpr c) {
            List<Expr> results = new ArrayList<>(c.whenClauses().stream().map(Expr.WhenClause::result).toList());
            if (c.elseExpr() != null) {
                results.add(c.elseExpr());
            }
            return commonType(results, layout);
        }
        if (expr instanceof Expr.FunctionCall fn) {
            return switch (fn.name().toUpperCase()) {
                case "COUNT" -> DataType.BIGINT;
                case "AVG" -> DataType.DOUBLE;
                case "SUM" -> DataType.DECIMAL;
                case "COALESCE" -> commonType(fn.args(), layout);
                case "MIN", "MAX", "ABS", "NULLIF" -> commonType(fn.args().stream().limit(1).toList(), layout);
                case "CURRENT_TIMESTAMP", "NOW", "DATE_TRUNC" -> DataType.TIMESTAMP;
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

    /** NULL literals do not count; mixed numbers and mixed dates widen, any other mix is VARCHAR. */
    private DataType commonType(List<Expr> exprs, RowContext.SchemaLayout layout) {
        Set<DataType> types = EnumSet.noneOf(DataType.class);
        for (Expr expr : exprs) {
            if (!(expr instanceof Expr.Literal lit) || !lit.value().isNull()) {
                types.add(inferExprType(expr, layout));
            }
        }
        if (types.size() == 1) {
            return types.iterator().next();
        }
        if (types.isEmpty() || !types.stream().allMatch(DataType::isNumeric)) {
            return types.equals(EnumSet.of(DataType.DATE, DataType.TIMESTAMP)) ? DataType.TIMESTAMP : DataType.VARCHAR;
        }
        return types.contains(DataType.DOUBLE) ? DataType.DOUBLE
                : types.contains(DataType.DECIMAL) ? DataType.DECIMAL : DataType.BIGINT;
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

    /** @param layout the single-table layout WHERE is evaluated against; decides which column refs are local */
    private List<LocatedRow> fetchCandidates(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            ExprEvaluator evaluator
    ) {
        Snapshot snap = tx.activeSnapshot();
        if (where != null) {
            List<RecordId> indexRids = tryIndexLookup(meta, layout, where, evaluator);
            if (indexRids != null) {
                db.recordIndexHit();
                List<LocatedRow> rows = new ArrayList<>(indexRids.size());
                Set<RecordId> uniqueRids = new LinkedHashSet<>(indexRids);
                for (RecordId rid : uniqueRids) {
                    byte[] raw = db.readVisible(meta, rid, snap);
                    if (raw != null) {
                        rows.add(new LocatedRow(rid, raw, RowCodec.decode(raw, meta.getColumns())));
                    }
                }
                return rows;
            }
        }
        db.recordFullScan();
        List<TableHeap.HeapRow> scan = db.scanVisible(meta, snap);
        List<LocatedRow> rows = new ArrayList<>(scan.size());
        for (TableHeap.HeapRow hr : scan) {
            rows.add(new LocatedRow(hr.rid(), hr.data(), RowCodec.decode(hr.data(), meta.getColumns())));
        }
        return rows;
    }

    private List<RecordId> tryIndexLookup(TableMetadata meta, RowContext.SchemaLayout layout, Expr where, ExprEvaluator evaluator) {
        List<Expr> conjuncts = new ArrayList<>();
        flattenAnd(where, conjuncts);

        Map<String, BPlusTree> indexTrees = db.getIndexesForTable(meta.getTableName());
        List<IndexDefinition> indexDefs = db.collectEffectiveIndexes(meta);

        // every probe returns a superset of the matching rows; the caller re-evaluates WHERE on each candidate
        for (IndexDefinition def : indexDefs) {
            if (def.getColumns().size() != 1) {
                continue;
            }
            String idxCol = def.getColumns().get(0);
            BPlusTree tree = indexTrees.get(def.getName().toLowerCase());
            if (tree == null) {
                continue;
            }
            DataType colType = meta.getColumn(idxCol).getType();

            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.Binary b && "=".equals(b.op())) {
                    Expr constant = constantOperand(b, idxCol, layout, evaluator);
                    if (constant != null) {
                        Probe p = probe(evaluator.eval(constant, null), colType, 0, true);
                        if (p.kind() == ProbeKind.EMPTY) {
                            return List.of();
                        }
                        if (p.kind() == ProbeKind.KEY) {
                            return tree.get(new IndexKey(p.key()));
                        }
                    }
                }
                if (pred instanceof Expr.InList inList && !inList.negated() && matchesColumn(inList.expr(), idxCol, layout)
                        && inList.values().stream().allMatch(v -> isConstantExpr(v, layout, evaluator))) {
                    List<RecordId> rids = new ArrayList<>();
                    boolean usable = true;
                    for (Expr valExpr : inList.values()) {
                        Probe p = probe(evaluator.eval(valExpr, null), colType, 0, true);
                        if (p.kind() == ProbeKind.GIVE_UP) {
                            usable = false;
                            break;
                        }
                        if (p.kind() == ProbeKind.KEY) {
                            rids.addAll(tree.get(new IndexKey(p.key())));
                        }
                    }
                    if (usable) {
                        return rids;
                    }
                }
            }

            IndexKey lowKey = null;
            boolean lowInc = false;
            IndexKey highKey = null;
            boolean highInc = false;

            for (Expr pred : conjuncts) {
                Probe lower = null;
                Probe upper = null;
                if (pred instanceof Expr.Between bet && !bet.negated() && matchesColumn(bet.expr(), idxCol, layout)
                        && isConstantExpr(bet.low(), layout, evaluator) && isConstantExpr(bet.high(), layout, evaluator)) {
                    lower = probe(evaluator.eval(bet.low(), null), colType, 1, true);
                    upper = probe(evaluator.eval(bet.high(), null), colType, -1, true);
                } else if (pred instanceof Expr.Binary b
                        && (">".equals(b.op()) || ">=".equals(b.op()) || "<".equals(b.op()) || "<=".equals(b.op()))) {
                    Expr constant = constantOperand(b, idxCol, layout, evaluator);
                    if (constant != null) {
                        // normalize to "column op constant"
                        String op = constant == b.right() ? b.op() : b.op().replace('<', '#').replace('>', '<').replace('#', '>');
                        boolean inclusive = op.endsWith("=");
                        Value v = evaluator.eval(constant, null);
                        if (op.startsWith(">")) {
                            lower = probe(v, colType, 1, inclusive);
                        } else {
                            upper = probe(v, colType, -1, inclusive);
                        }
                    }
                }
                if (lower != null) {
                    if (lower.kind() == ProbeKind.EMPTY) {
                        return List.of();
                    }
                    if (lower.kind() == ProbeKind.KEY) {
                        lowKey = new IndexKey(lower.key());
                        lowInc = lower.inclusive();
                    }
                }
                if (upper != null) {
                    if (upper.kind() == ProbeKind.EMPTY) {
                        return List.of();
                    }
                    if (upper.kind() == ProbeKind.KEY) {
                        highKey = new IndexKey(upper.key());
                        highInc = upper.inclusive();
                    }
                }
            }

            if (lowKey != null || highKey != null) {
                return tree.rangeScan(lowKey, lowInc, highKey, highInc);
            }
        }
        return null;
    }

    private enum ProbeKind {
        KEY,
        UNBOUNDED,
        EMPTY,
        GIVE_UP
    }

    private record Probe(ProbeKind kind, Value key, boolean inclusive) {
        static final Probe EMPTY = new Probe(ProbeKind.EMPTY, null, false);
        static final Probe UNBOUNDED = new Probe(ProbeKind.UNBOUNDED, null, false);
        static final Probe GIVE_UP = new Probe(ProbeKind.GIVE_UP, null, false);
    }

    /**
     * Index key for "column op v". side: 0 equality, 1 lower bound, -1 upper bound.
     * INT/BIGINT bounds use the exact value so 5.7 never truncates to 5; NULL never matches.
     */
    private static Probe probe(Value v, DataType colType, int side, boolean inclusive) {
        if (v.isNull()) {
            return Probe.EMPTY;
        }
        if (colType != DataType.INT && colType != DataType.BIGINT) {
            // a cross-type key may sort differently (VARCHAR vs number) or truncate (TIMESTAMP into DATE)
            boolean sameOrder = v.getType() == colType
                    || colType == DataType.DECIMAL && (v.getType() == DataType.INT || v.getType() == DataType.BIGINT);
            return sameOrder ? new Probe(ProbeKind.KEY, Value.coerce(v, colType), inclusive) : Probe.GIVE_UP;
        }
        if (v.getType() == DataType.DOUBLE) {
            double d = v.asDouble();
            if (Double.isNaN(d)) {
                return Probe.GIVE_UP;
            }
            if (Double.isInfinite(d)) {
                return side == 0 || (side > 0) == (d > 0) ? Probe.EMPTY : Probe.UNBOUNDED;
            }
        }
        if (!v.getType().isNumeric() && v.getType() != DataType.VARCHAR) {
            return Probe.GIVE_UP;
        }
        BigDecimal exact;
        try {
            exact = v.asBigDecimal();
        } catch (SeonSqlException e) {
            return Probe.GIVE_UP;
        }
        BigDecimal min = BigDecimal.valueOf(colType == DataType.INT ? Integer.MIN_VALUE : Long.MIN_VALUE);
        BigDecimal max = BigDecimal.valueOf(colType == DataType.INT ? Integer.MAX_VALUE : Long.MAX_VALUE);
        boolean integral = exact.signum() == 0 || exact.stripTrailingZeros().scale() <= 0;
        if (side == 0) {
            if (!integral || exact.compareTo(min) < 0 || exact.compareTo(max) > 0) {
                return Probe.EMPTY;
            }
            return new Probe(ProbeKind.KEY, integerKey(exact, colType), true);
        }
        BigDecimal bound = exact;
        boolean inc = inclusive;
        if (!integral) {
            bound = exact.setScale(0, side > 0 ? RoundingMode.CEILING : RoundingMode.FLOOR);
            inc = true;
        }
        if (side > 0) {
            if (bound.compareTo(max) > 0) {
                return Probe.EMPTY;
            }
            if (bound.compareTo(min) < 0) {
                return Probe.UNBOUNDED;
            }
        } else {
            if (bound.compareTo(min) < 0) {
                return Probe.EMPTY;
            }
            if (bound.compareTo(max) > 0) {
                return Probe.UNBOUNDED;
            }
        }
        return new Probe(ProbeKind.KEY, integerKey(bound, colType), inc);
    }

    private static Value integerKey(BigDecimal integral, DataType colType) {
        return colType == DataType.INT ? Value.ofInt(integral.intValueExact()) : Value.ofBigInt(integral.longValueExact());
    }

    private void flattenAnd(Expr expr, List<Expr> out) {
        if (expr instanceof Expr.Binary b && "AND".equalsIgnoreCase(b.op())) {
            flattenAnd(b.left(), out);
            flattenAnd(b.right(), out);
        } else {
            out.add(expr);
        }
    }

    /** @return the constant side of "column op constant" or "constant op column", else null */
    private Expr constantOperand(Expr.Binary b, String colName, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if (matchesColumn(b.left(), colName, layout) && isConstantExpr(b.right(), layout, evaluator)) {
            return b.right();
        }
        if (matchesColumn(b.right(), colName, layout) && isConstantExpr(b.left(), layout, evaluator)) {
            return b.left();
        }
        return null;
    }

    /** @return true when expr is a reference that resolves to colName of the scanned table (its name or alias) */
    private static boolean matchesColumn(Expr expr, String colName, RowContext.SchemaLayout layout) {
        if (!(expr instanceof Expr.ColumnRef ref) || !ref.columnName().equalsIgnoreCase(colName)) {
            return false;
        }
        int idx = layout.tryResolve(ref.qualifier(), ref.columnName());
        return idx >= 0 && layout.getSlots().get(idx).columnName().equalsIgnoreCase(colName);
    }

    /** Constant for the whole scan: literals, parameters, and columns of an enclosing query's current row. */
    private static boolean isConstantExpr(Expr expr, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if (expr instanceof Expr.Literal || expr instanceof Expr.Parameter) {
            return true;
        }
        if (expr instanceof Expr.ColumnRef ref) {
            return evaluator.isOuterReference(ref, layout);
        }
        if (expr instanceof Expr.Unary u) {
            return isConstantExpr(u.expr(), layout, evaluator);
        }
        if (expr instanceof Expr.CastExpr c) {
            return isConstantExpr(c.expr(), layout, evaluator);
        }
        return false;
    }

    private enum FkScope {
        OTHER_TABLES,
        SELF
    }

    /** @param oldValues the row before an UPDATE (an unchanged FK value is not re-checked), null for INSERT */
    private void validateForeignKeys(TableMetadata meta, Value[] rowValues, Value[] oldValues, FkScope scope, Transaction tx) {
        for (ForeignKeyDefinition fk : meta.getForeignKeys()) {
            boolean selfRef = fk.getReferencedTable().equalsIgnoreCase(meta.getTableName());
            if (selfRef ? scope == FkScope.OTHER_TABLES : scope == FkScope.SELF) {
                continue;
            }
            int colIdx = meta.getColumnIndex(fk.getColumnName());
            if (colIdx < 0) {
                continue;
            }
            Value fkVal = rowValues[colIdx];
            if (fkVal == null || fkVal.isNull()) {
                continue;
            }
            if (oldValues != null && !oldValues[colIdx].isNull() && oldValues[colIdx].compareTo(fkVal) == 0) {
                continue;
            }
            if (!db.getCatalog().hasTable(fk.getReferencedTable())) {
                continue;
            }
            TableMetadata refMeta = db.getCatalog().getTable(fk.getReferencedTable());
            db.acquireStatementReadLock(tx, refMeta.getTableName());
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
            boolean found = existsValueInTable(refMeta, refColName, refColIdx, coercedRefVal, tx, !selfRef);
            if (!found) {
                throw new SeonSqlException(
                        SqlState.FOREIGN_KEY_VIOLATION,
                        "Foreign key violation on " + meta.getTableName() + "." + fk.getColumnName() + " = " + fkVal
                );
            }
        }
    }

    /** @param isParentUnique false only for a target column that lost (or, in a legacy catalog, never had) a unique key */
    private record IncomingKey(TableMetadata child, String childColumn, int childIdx, DataType childType, int parentIdx,
                               ForeignKeyDefinition.Action onDelete, ForeignKeyDefinition.Action onUpdate, boolean isParentUnique) {
    }

    /** Foreign keys of every table (this one included) that reference a column of parent. */
    private List<IncomingKey> incomingForeignKeys(TableMetadata parent) {
        List<IncomingKey> result = new ArrayList<>();
        for (TableMetadata child : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition fk : child.getForeignKeys()) {
                if (!fk.getReferencedTable().equalsIgnoreCase(parent.getTableName())) {
                    continue;
                }
                String refCol = fk.getReferencedColumn();
                if (refCol == null || refCol.isEmpty()) {
                    refCol = parent.getPrimaryKeyColumns().isEmpty()
                            ? parent.getColumns().get(0).getName()
                            : parent.getPrimaryKeyColumns().get(0);
                }
                int parentIdx = parent.getColumnIndex(refCol);
                int childIdx = child.getColumnIndex(fk.getColumnName());
                if (parentIdx >= 0 && childIdx >= 0) {
                    result.add(new IncomingKey(child, fk.getColumnName(), childIdx, child.getColumns().get(childIdx).getType(), parentIdx,
                            fk.getOnDelete(), fk.getOnUpdate(), isUniqueColumn(parent, refCol)));
                }
            }
        }
        return result;
    }

    private boolean existsValueInTable(TableMetadata meta, String colName, int colIdx, Value val, Transaction tx, boolean lockShared) {
        // Use a fresh latest snapshot so FK checks observe rows committed while waiting for row locks
        Snapshot snap = db.getTransactionManager().takeSnapshot(tx.getTxId());
        try {
            Map<String, BPlusTree> indexes = db.getIndexesForTable(meta.getTableName());
            for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
                if (def.getColumns().size() == 1 && def.getColumns().get(0).equalsIgnoreCase(colName)) {
                    BPlusTree tree = indexes.get(def.getName().toLowerCase());
                    if (tree != null) {
                        for (RecordId rid : tree.get(new IndexKey(val))) {
                            byte[] raw = db.readVisible(meta, rid, snap);
                            if (raw == null) {
                                continue;
                            }
                            Value[] row = RowCodec.decode(raw, meta.getColumns());
                            if (row[colIdx].isNull() || row[colIdx].compareTo(val) != 0) {
                                continue;
                            }
                            if (lockShared) {
                                db.acquireRowLock(tx, meta.getTableName(), rid, RowLockMode.SHARED);
                                // Re-check latest committed state after acquiring SHARED row lock so concurrent parent DELETE cannot race
                                var latest = db.getVersionStore().resolveLatestCommittedOrSelf(
                                        meta.getTableName(), rid, tx.getTxId(), db.getTransactionManager());
                                if (latest != null && latest.deleted()) {
                                    continue;
                                }
                            }
                            return true;
                        }
                        return false;
                    }
                }
            }
            for (TableHeap.HeapRow hr : db.scanVisible(meta, snap)) {
                Value[] row = RowCodec.decode(hr.data(), meta.getColumns());
                if (!row[colIdx].isNull() && row[colIdx].compareTo(val) == 0) {
                    if (lockShared) {
                        db.acquireRowLock(tx, meta.getTableName(), hr.rid(), RowLockMode.SHARED);
                        var latest = db.getVersionStore().resolveLatestCommittedOrSelf(
                                meta.getTableName(), hr.rid(), tx.getTxId(), db.getTransactionManager());
                        if (latest != null && latest.deleted()) {
                            continue;
                        }
                    }
                    return true;
                }
            }
            return false;
        } finally {
            db.getTransactionManager().releaseSnapshot(snap);
        }
    }

    private static int toIntIdentity(long nextId) {
        try {
            return Math.toIntExact(nextId);
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Identity value " + nextId + " out of range for INT", e);
        }
    }

    private Value resolveDefaultValue(ColumnDefinition col) {
        String lit = col.getDefaultLiteral();
        if (lit == null) {
            return Value.ofNull(col.getType());
        }
        if ("CURRENT_TIMESTAMP".equalsIgnoreCase(lit)) {
            return ColumnAssignment.assign(Value.ofTimestamp(Timestamp.from(Instant.now())), col);
        }
        if ("CURRENT_DATE".equalsIgnoreCase(lit)) {
            return ColumnAssignment.assign(Value.ofDate(Date.valueOf(LocalDate.now())), col);
        }
        return ColumnAssignment.assign(Value.ofVarchar(lit), col);
    }

    private static Expr checkExpr(String sqlText) {
        Expr cached = CHECK_EXPRS.get(sqlText);
        if (cached != null) {
            return cached;
        }
        // also guards CHECK text read back from a catalog file, not only new DDL
        if (sqlText.length() > MAX_CHECK_TEXT) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "CHECK text longer than " + MAX_CHECK_TEXT + " characters");
        }
        Expr parsed = SqlParser.parseStandaloneExpression(sqlText);
        ExprEvaluator.validateCheckExpression(parsed);
        if (CHECK_EXPRS.size() >= 4096) {
            CHECK_EXPRS.clear();
        }
        CHECK_EXPRS.put(sqlText, parsed);
        return parsed;
    }

    /** Validates a new CHECK against the table's columns and assigns the __ck_n name when it has none. */
    private static CheckConstraint prepareCheck(
            String tableName,
            List<ColumnDefinition> columns,
            List<CheckConstraint> existing,
            CheckConstraint chk
    ) {
        Expr expr = checkExpr(chk.sqlText());
        for (Expr.ColumnRef ref : ExprEvaluator.collectColumnRefs(expr)) {
            boolean known = (ref.qualifier() == null || ref.qualifier().equalsIgnoreCase(tableName))
                    && columns.stream().anyMatch(c -> c.getName().equalsIgnoreCase(ref.columnName()));
            if (!known) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "CHECK references unknown column: " + ref.columnName());
            }
        }
        String name = chk.name();
        if (name == null || name.isBlank()) {
            int max = 0;
            for (CheckConstraint c : existing) {
                if (c.name().startsWith("__ck_")) {
                    try {
                        max = Math.max(max, Integer.parseInt(c.name().substring(5)));
                    } catch (NumberFormatException ignored) {
                        // a user may name a constraint __ck_x; it does not take part in numbering
                    }
                }
            }
            name = "__ck_" + (max + 1);
        } else {
            String requested = name;
            if (existing.stream().anyMatch(c -> c.name().equalsIgnoreCase(requested))) {
                throw new SeonSqlException(SqlState.DUPLICATE_OBJECT, "Constraint already exists: " + name);
            }
        }
        return new CheckConstraint(name, chk.sqlText());
    }

    /** @throws SeonSqlException 23514 when a check is FALSE; UNKNOWN passes */
    private void validateChecks(TableMetadata meta, List<CheckConstraint> checks, RowContext row, ExprEvaluator evaluator) {
        for (CheckConstraint chk : checks) {
            Value v = evaluator.eval(checkExpr(chk.sqlText()), row);
            if (!v.isNull() && !v.asBoolean()) {
                throw new SeonSqlException(SqlState.CHECK_VIOLATION,
                        "Check constraint " + chk.name() + " violated on table " + meta.getTableName());
            }
        }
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

    private record PendingUpdate(LocatedRow row, Value[] newValues) {
    }

    private record EquiJoinKeys(int leftIndex, int rightIndex) {
    }

    private record ProjectedRow(Value[] values, RowContext context, List<RowContext> groupRows) {
    }
}

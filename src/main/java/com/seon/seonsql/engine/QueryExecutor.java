package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.CheckConstraint;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.index.BPlusTree;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import com.seon.seonsql.tx.MvccVersionStore;
import com.seon.seonsql.tx.Snapshot;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.ColumnAssignment;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class QueryExecutor {
    private static final int MAX_CHECK_TEXT = 8192;
    private static final int MIN_SPARE_READS = 100;
    /** An index join reads at most one in this many rows of the right table; past that one scan is cheaper. */
    private static final int INDEX_JOIN_RATIO = 10;
    /** Estimated memory of one row a join keeps, without its cells: the array, its list entry and its RowContext. */
    private static final int JOINED_ROW_BYTES = 64;
    /** Parsed CHECK text; parsing is pure, so the cache is shared by every database. */
    private static final Map<String, Expr> CHECK_EXPRS = new ConcurrentHashMap<>();

    private final SeonDatabase db;
    private final IndexPlanner indexPlanner;

    public QueryExecutor(SeonDatabase db) {
        this.db = db;
        this.indexPlanner = new IndexPlanner(db);
    }

    public QueryResult executeSql(String sql, Transaction tx, List<Value> params) {
        Statement stmt = SqlParser.parse(sql);
        return execute(stmt, tx, params == null ? Collections.emptyList() : params);
    }

    public QueryResult execute(Statement stmt, Transaction tx, List<Value> params) {
        boolean isDml = stmt instanceof Statement.InsertStmt || stmt instanceof Statement.UpdateStmt
                || stmt instanceof Statement.DeleteStmt;
        tx.getLimit().check();
        if (isDml) {
            // ahead of the snapshot: a statement that waits here must not keep old row versions needed
            db.ensureDmlWriter(tx);
        }
        db.beginStatement(tx);
        boolean success = false;
        try {
            QueryResult result = dispatch(stmt, tx, params);
            // virtual tables and catalog reads take no table lock, so a writer poisoned meanwhile could show through
            db.checkNotPoisoned();
            success = true;
            return result;
        } finally {
            // undoing a stopped statement must not stop halfway
            tx.setLimit(StatementLimit.NONE);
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
        return s.forUpdate() || hasLockingSubquery(s);
    }

    private static boolean hasLockingSubquery(Statement.SelectStmt s) {
        if (needsWriter(s.where()) || needsWriter(s.having()) || needsWriter(s.limit()) || needsWriter(s.offset())) {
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
            case Expr.BoundColumn c -> false;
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
            case DROP_COLUMN -> dropColumn(meta, stmt);
            case ALTER_COLUMN_TYPE -> alterColumnType(meta, stmt.addedColumn());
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
                BPlusTree tree = db.buildIndex(meta, def);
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
                for (TableHeap.HeapRow hr : db.scanLive(meta)) {
                    Value[] values = RowCodec.decode(hr.data(), meta.getColumns());
                    for (String col : pkCols) {
                        if (values[meta.getColumnIndex(col)].isNull()) {
                            throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "Column " + col + " contains NULL values");
                        }
                    }
                }
                BPlusTree tree = db.buildIndex(meta, new IndexDefinition("__pk", meta.getTableName(), pkCols, true));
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
        if (!col.isNullable() && defaultValue.isNull() && !db.scanLive(meta).isEmpty()) {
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
        if (defaultValue.isNull()) {
            db.rebuildIndexesForTable(meta);
        } else {
            // decode pads the new column with NULL; rewrite every row with the single evaluated default
            db.rewriteRows(meta, bytes -> {
                Value[] values = RowCodec.decode(bytes, meta.getColumns());
                values[newIdx] = defaultValue;
                return RowCodec.encode(values, meta.getColumns());
            });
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
    private void alterColumnType(TableMetadata meta, ColumnDefinition requested) {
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
            for (TableHeap.HeapRow hr : db.scanLive(meta)) {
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

    private void dropColumn(TableMetadata meta, Statement.AlterTableStmt stmt) {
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
        List<ColumnDefinition> oldColumns = List.copyOf(meta.getColumns());
        meta.dropColumn(name);
        db.rewriteRows(meta, bytes -> {
            Value[] old = RowCodec.decode(bytes, oldColumns);
            Value[] kept = new Value[old.length - 1];
            System.arraycopy(old, 0, kept, 0, dropIdx);
            System.arraycopy(old, dropIdx + 1, kept, dropIdx, old.length - dropIdx - 1);
            return RowCodec.encode(kept, meta.getColumns());
        });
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
        for (TableHeap.HeapRow hr : db.scanLive(meta)) {
            Value v = RowCodec.decode(hr.data(), meta.getColumns())[childIdx];
            if (!v.isNull() && !existsValueInTable(parent, resolved.getReferencedColumn(), parentIdx, Value.coerce(v, parentType), tx, false)) {
                throw new SeonSqlException(SqlState.FOREIGN_KEY_VIOLATION,
                        "Foreign key violation on " + meta.getTableName() + "." + fk.getColumnName() + " = " + v);
            }
        }
        meta.addForeignKey(resolved);
    }

    private void validateExistingRows(TableMetadata meta, CheckConstraint chk, Transaction tx) {
        RowChecks check = new RowChecks(meta, List.of(chk), new ExprEvaluator(this, tx, List.of()));
        for (TableHeap.HeapRow hr : db.scanLive(meta)) {
            check.validate(RowCodec.decode(hr.data(), meta.getColumns()));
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
        BPlusTree tree = db.buildIndex(meta, idxDef);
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
        RowChecks checks = new RowChecks(meta, meta.getChecks(), evaluator);

        for (List<Expr> rowExprs : stmt.rows()) {
            tx.getLimit().check();
            if (!rowExprs.isEmpty() && rowExprs.size() != targetColIndices.length) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match value count");
            }
            Value[] rowValues = new Value[tableCols.size()];
            boolean[] provided = new boolean[tableCols.size()];
            long explicitId = 0;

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
                        long nextId = db.nextAutoIncrement(tx, meta);
                        Value idVal = col.getType() == DataType.INT ? Value.ofInt(toIntIdentity(nextId)) : Value.ofBigInt(nextId);
                        rowValues[i] = idVal;
                        generatedKeys.add(idVal);
                    } else if (col.getDefaultLiteral() != null) {
                        rowValues[i] = resolveDefaultValue(col);
                    } else {
                        rowValues[i] = Value.ofNull(col.getType());
                    }
                } else if (col.isAutoIncrement() && !rowValues[i].isNull()) {
                    explicitId = Math.max(explicitId, rowValues[i].asLong());
                    generatedKeys.add(rowValues[i]);
                }

                if (!col.isNullable() && (rowValues[i] == null || rowValues[i].isNull())) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
            }

            checks.validate(rowValues);
            validateForeignKeys(meta, rowValues, null, FkScope.OTHER_TABLES, tx);

            db.insertRow(tx, meta, rowValues);
            inserted.add(rowValues);
            insertedCount++;
            if (insertedCount == stmt.rows().size()) {
                // a row may reference itself or a later row of the same statement
                for (Value[] row : inserted) {
                    validateForeignKeys(meta, row, null, FkScope.SELF, tx);
                }
            }
            // last, because a refused row must not use up the numbers below its own
            if (explicitId > 0) {
                db.advanceAutoIncrement(tx, meta, explicitId);
            }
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
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        List<BoundSet> sets = stmt.assignments().stream()
                .map(sc -> new BoundSet(sc.columnName(), meta.getColumnIndex(sc.columnName()), binder.bind(sc.value()))).toList();

        // each row is checked for a duplicate key as it is written, so the order of rows decides about id = id + 1
        boolean isUniqueKeySet = db.collectEffectiveIndexes(meta).stream().filter(IndexDefinition::isUnique)
                .flatMap(def -> def.getColumns().stream())
                .anyMatch(col -> stmt.assignments().stream().anyMatch(sc -> sc.columnName().equalsIgnoreCase(col)));
        // Phase 1: evaluate WHERE against the pre-statement snapshot, acquire row locks (following RC update chains / RR conflict check),
        // and evaluate all SET expressions before any mutation is applied
        List<PendingUpdate> planned = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        forEachMatchToLock(meta, tx, layout, stmt.where(), evaluator, isUniqueKeySet, (rid, row) -> {
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                return true;
            }
            boolean isMoved = !locked.rid().equals(rid);
            RowContext evalCtx = isMoved ? new RowContext(layout, RowCodec.decode(locked.rowBytes(), cols)) : row;
            if (isMoved && !evaluator.evalBoolean(stmt.where(), evalCtx)) {
                return true;
            }
            Value[] currentValues = evalCtx.getValues();
            Value[] newValues = Arrays.copyOf(currentValues, currentValues.length);
            for (BoundSet set : sets) {
                if (set.slot() < 0) {
                    throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + set.columnName());
                }
                ColumnDefinition col = cols.get(set.slot());
                Value v = set.value() instanceof Expr.DefaultExpr
                        ? resolveDefaultValue(col)
                        : ColumnAssignment.assign(evaluator.eval(set.value(), evalCtx), col);
                if (!col.isNullable() && v.isNull()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column: " + col.getName());
                }
                newValues[set.slot()] = v;
            }
            planned.add(new PendingUpdate(locked, currentValues, newValues));
            return true;
        });

        // Phase 2: apply all validated updates and referential actions
        int updatedCount = 0;
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        RowChecks checks = new RowChecks(meta, meta.getChecks(), evaluator);
        for (PendingUpdate pu : planned) {
            tx.getLimit().check();
            Value[] oldValues = pu.oldValues();
            Value[] newValues = pu.newValues();
            checks.validate(newValues);
            validateForeignKeys(meta, newValues, oldValues, FkScope.OTHER_TABLES, tx);

            RecordId newRid = db.updateRow(tx, meta, pu.locked().rid(), pu.locked().rowBytes(), newValues);
            refs.checkSelfReferenceAtEnd(meta, newRid, oldValues, newValues);
            refs.updated(meta, oldValues, newValues, newRid);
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

        // Phase 1: evaluate WHERE against the pre-statement snapshot and acquire row locks
        List<PendingDelete> matched = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        forEachMatchToLock(meta, tx, layout, stmt.where(), evaluator, false, (rid, row) -> {
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                return true;
            }
            boolean isMoved = !locked.rid().equals(rid);
            RowContext current = isMoved ? new RowContext(layout, RowCodec.decode(locked.rowBytes(), cols)) : row;
            if (!isMoved || evaluator.evalBoolean(stmt.where(), current)) {
                matched.add(new PendingDelete(locked, current.getValues()));
            }
            return true;
        });

        // Phase 2: apply deletions and referential actions
        int deletedCount = 0;
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        for (PendingDelete pd : matched) {
            tx.getLimit().check();
            db.deleteRow(tx, meta, pd.locked().rid(), pd.locked().rowBytes());
            refs.deleted(meta, pd.oldValues(), pd.locked().rid());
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
        private final Map<String, RowChecks> rowChecks = new HashMap<>();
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
                tx.getLimit().check();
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
                        parentKeys = readValues(parent, in.parentIdx(), tx.activeSnapshot(), tx);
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
            List<RecordId> childRids = new ArrayList<>();
            Snapshot freshChildSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
            try {
                VisibleRows childRows = db.openRows(child, freshChildSnap);
                for (int pageId : child.getPageIds()) {
                    tx.getLimit().check();
                    childRows.loadPage(pageId);
                    while (childRows.next()) {
                        Value key = childRows.row().value(in.childIdx());
                        if (!key.isNull() && (deletedKeys.contains(key) || movedKeys.containsKey(key))) {
                            childRids.add(childRows.rid());
                        }
                    }
                }
            } finally {
                db.getTransactionManager().releaseSnapshot(freshChildSnap);
            }
            for (RecordId rid : childRids) {
                tx.getLimit().check();
                SeonDatabase.LockedRow lockedChild = db.lockAndResolveForWrite(tx, child, rid);
                if (lockedChild == null) {
                    continue;
                }
                Value[] row = RowCodec.decode(lockedChild.rowBytes(), cols);
                Value key = row[in.childIdx()];
                boolean isDelete = deletedKeys.contains(key);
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
                rowChecks.computeIfAbsent(child.getTableName().toLowerCase(), k -> new RowChecks(child, child.getChecks(), evaluator))
                        .validate(newRow);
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
    }

    /** @return the values of a column that snap sees, without NULL */
    private Set<Value> readValues(TableMetadata meta, int column, Snapshot snap, Transaction tx) {
        Set<Value> values = new HashSet<>();
        VisibleRows rows = db.openRows(meta, snap);
        for (int pageId : meta.getPageIds()) {
            tx.getLimit().check();
            rows.loadPage(pageId);
            while (rows.next()) {
                if (!rows.row().isNull(column)) {
                    values.add(rows.row().value(column));
                }
            }
        }
        return values;
    }

    /** @return membership test for the child FK column; an unindexed child is scanned once per statement */
    private Predicate<Value> childKeyLookup(IncomingKey in, Transaction tx) {
        db.acquireStatementReadLock(tx, in.child().getTableName());
        boolean indexed = db.collectEffectiveIndexes(in.child()).stream()
                .anyMatch(d -> d.getColumns().size() == 1 && d.getColumns().get(0).equalsIgnoreCase(in.childColumn()));
        if (indexed) {
            return v -> existsValueInTable(in.child(), in.childColumn(), in.childIdx(), v, tx, false);
        }
        Snapshot freshSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
        try {
            return readValues(in.child(), in.childIdx(), freshSnap, tx)::contains;
        } finally {
            db.getTransactionManager().releaseSnapshot(freshSnap);
        }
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
        // names resolve against all tables: a later table may own a qualifier that is used twice
        RowContext.SchemaLayout joined = layout;
        if (!stmt.joins().isEmpty()) {
            joined = new RowContext.SchemaLayout();
            joined.addTable(baseMeta.getTableName(), stmt.from().alias(), baseMeta.getColumns());
            for (Statement.JoinClause jc : stmt.joins()) {
                TableMetadata meta = db.getCatalog().getTable(jc.table().tableName());
                joined.addTable(meta.getTableName(), jc.table().alias(), meta.getColumns());
            }
        }
        // without a join WHERE is done with once a row is read
        BitSet columns = ColumnBinder.columnsRead(stmt.joins().isEmpty() ? stmt.withoutWhere() : stmt, joined);

        boolean hasAggregate = !stmt.groupBy().isEmpty()
                || stmt.having() != null
                || stmt.items().stream().anyMatch(it -> !it.allColumns() && ExprEvaluator.containsAggregate(it.expr()));
        if (stmt.lockWait().isSkipLocked() && (!stmt.joins().isEmpty() || hasAggregate || stmt.distinct())) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "SKIP LOCKED is not supported with a join, an aggregate, GROUP BY, HAVING or DISTINCT");
        }
        // DISTINCT and ORDER BY never empty a non-empty result; aggregates, LIMIT and OFFSET can
        boolean isFirstMatchEnough = isExistsOnly && !hasAggregate && stmt.limit() == null && stmt.offset() == null;
        List<RowContext> filtered = null;
        Aggregation aggregation = null;
        IndexPlanner.SortedScan indexOrder = null;
        if (stmt.joins().isEmpty() && !stmt.forUpdate() && !hasAggregate) {
            List<IndexPlanner.SortKey> sortKeys = isFirstMatchEnough ? List.of() : sortKeysOf(stmt, layout, evaluator);
            if (sortKeys != null) {
                IndexPlanner.Conditions conditions = new IndexPlanner.Conditions(baseMeta, layout, stmt.where(), evaluator);
                List<IndexPlanner.SortKey> openKeys = sortKeys.stream()
                        .filter(k -> conditions.of(k.columnName()).equal() == null).toList();
                indexOrder = openKeys.isEmpty() ? null : indexPlanner.planSorted(conditions, openKeys);
                long rowsNeeded = isFirstMatchEnough ? 1 : rowsNeeded(stmt, evaluator);
                if (rowsNeeded == 0) {
                    filtered = new ArrayList<>();
                } else if (rowsNeeded < Integer.MAX_VALUE && (openKeys.isEmpty() || indexOrder != null)) {
                    filtered = readFirstMatches(baseMeta, tx, layout, stmt.where(), evaluator, columns, conditions, (int) rowsNeeded, indexOrder);
                }
            }
        } else if (stmt.joins().isEmpty() && !stmt.forUpdate()) {
            filtered = readForAggregates(stmt, baseMeta, tx, layout, evaluator, columns);
        } else if (stmt.joins().isEmpty() && !hasAggregate && !stmt.distinct() && !hasLockingSubquery(stmt)
                && !ExprEvaluator.containsNextValue(stmt)) {
            long rowsNeeded = rowsNeeded(stmt, evaluator);
            filtered = rowsNeeded < Integer.MAX_VALUE
                    ? lockFirstMatches(stmt, baseMeta, tx, layout, evaluator, (int) rowsNeeded) : null;
        }

        if (filtered != null) {
            // everything the result needs is read
        } else if (stmt.joins().isEmpty()) {
            List<RowContext> matches = new ArrayList<>();
            IndexPlanner.SortedScan order = indexOrder != null && indexOrder.hasTies() ? indexOrder : null;
            if (order != null) {
                // rows that tie come as they do when LIMIT is read from the index, or a page would repeat rows of another
                List<LocatedRow> located = new ArrayList<>();
                order.slots().forEach(columns::set);
                forEachMatch(baseMeta, tx, layout, stmt.where(), evaluator, columns, false,
                        match -> located.add(new LocatedRow(match.rid(), match.row())));
                located.sort((a, b) -> order.compare(a.row().getValues(), a.rid(), b.row().getValues(), b.rid()));
                located.forEach(lr -> matches.add(lr.row()));
            } else if (stmt.forUpdate()) {
                Set<RecordId> lockedTips = new HashSet<>();
                forEachMatchToLock(baseMeta, tx, layout, stmt.where(), evaluator, false, (rid, row) -> {
                    RowContext latest = lockMatch(stmt, baseMeta, tx, evaluator, lockedTips, rid, row);
                    if (latest == null) {
                        return true;
                    }
                    matches.add(latest);
                    return !isFirstMatchEnough;
                });
            } else {
                aggregation = hasAggregate ? planEarly(stmt, layout, evaluator) : null;
                Aggregation early = aggregation;
                Consumer<RowContext> target = early != null ? early::add : matches::add;
                Predicate<MatchReader> onMatch = early != null && early.isDirect() ? match -> {
                    early.add(match);
                    return true;
                } : match -> {
                    target.accept(match.row());
                    return true;
                };
                forEachMatch(baseMeta, tx, layout, stmt.where(), evaluator, columns, false, onMatch);
            }
            filtered = matches;
        } else {
            // a RIGHT JOIN returns rows for every unmatched right row, so no earlier row may be missing
            boolean isIndexUsable = !stmt.forUpdate() && !ExprEvaluator.containsNextValue(stmt)
                    && stmt.joins().stream().noneMatch(jc -> jc.joinType() == Statement.JoinType.RIGHT);
            Expr[] whereByStep = isIndexUsable ? splitWhereByJoin(stmt, baseMeta, joined, evaluator) : null;
            List<Value[]> baseRows = new ArrayList<>();
            List<RecordId> ridsToLock = new ArrayList<>();
            forEachMatch(baseMeta, tx, layout, isIndexUsable ? whereByStep[0] : null, evaluator, columns, false,
                    match -> stmt.forUpdate() ? ridsToLock.add(match.rid()) : baseRows.add(match.values()));
            List<Value[]> workingRows = stmt.forUpdate() ? lockRows(tx, baseMeta, ridsToLock, stmt.lockWait()) : baseRows;
            long heldBytes = 0;
            for (int i = 0; i < stmt.joins().size(); i++) {
                Statement.JoinClause jc = stmt.joins().get(i);
                TableMetadata rightMeta = db.getCatalog().getTable(jc.table().tableName());
                int leftWidth = layout.size();
                layout.addTable(rightMeta.getTableName(), jc.table().alias(), rightMeta.getColumns());
                Expr on = jc.joinType() == Statement.JoinType.CROSS ? null : jc.onCondition();
                Expr where = null;
                boolean isLast = i == stmt.joins().size() - 1;
                if (isIndexUsable) {
                    // a LEFT JOIN decides about its NULL row before WHERE sees any row
                    boolean isLeft = jc.joinType() == Statement.JoinType.LEFT;
                    on = isLeft ? on : and(on, whereByStep[i + 1]);
                    where = and(isLeft ? whereByStep[i + 1] : null, isLast ? whereByStep[i + 2] : null);
                }
                JoinOutput output = new JoinOutput(layout, on, where, evaluator, tx.getLimit(), heldBytes,
                        isIndexUsable && isLast && isFirstMatchEnough);
                VisibleRows visible = db.openRows(rightMeta, tx.activeSnapshot());
                MatchReader rightRows = new MatchReader(visible, rightMeta, layout, null, evaluator,
                        columns.get(leftWidth, layout.size()));
                executeJoin(output, workingRows, rightMeta, rightRows, leftWidth, jc.joinType(), tx, stmt, isIndexUsable);
                workingRows = output.rows;
                heldBytes = output.usedBytes();
            }
            filtered = new ArrayList<>();
            aggregation = hasAggregate ? planEarly(stmt, layout, evaluator) : null;
            Consumer<RowContext> target = aggregation != null ? aggregation::add : filtered::add;
            Expr where = isIndexUsable ? null : new ColumnBinder(layout, evaluator).bind(stmt.where());
            int checked = 0;
            for (Value[] rowVals : workingRows) {
                tx.getLimit().checkAt(++checked);
                RowContext ctx = new RowContext(layout, rowVals, boundary);
                if (evaluator.evalBoolean(where, ctx)) {
                    target.accept(ctx);
                    if (isFirstMatchEnough) {
                        break;
                    }
                }
            }
        }

        List<Statement.SelectItem> expandedItems = expandSelectItems(stmt.items(), layout);
        List<QueryResult.ResultColumn> resultColumns = buildResultColumns(expandedItems, layout, boundary);

        List<ProjectedRow> projected;
        List<Expr> sortExprs;
        if (hasAggregate) {
            if (aggregation == null) {
                aggregation = planAggregation(stmt, expandedItems, layout, evaluator);
                int grouped = 0;
                for (RowContext row : filtered) {
                    tx.getLimit().checkAt(++grouped);
                    aggregation.add(row);
                }
            }
            projected = projectGroups(aggregation, evaluator, tx);
            sortExprs = aggregation.orderBy();
        } else {
            projected = project(expandedItems, layout, filtered, evaluator, tx);
            sortExprs = bindOrderBy(stmt, layout, evaluator);
        }

        if (!stmt.orderBy().isEmpty()) {
            Comparator<ProjectedRow> order = orderByComparator(stmt, resultColumns, sortExprs, evaluator);
            tx.getLimit().check();
            projected.sort(order);
            tx.getLimit().check();
        }

        List<Value[]> finalRows = new ArrayList<>(projected.size());
        if (stmt.distinct()) {
            Set<List<Value>> seen = new LinkedHashSet<>();
            int compared = 0;
            for (ProjectedRow pr : projected) {
                tx.getLimit().checkAt(++compared);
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

    private static List<ProjectedRow> project(
            List<Statement.SelectItem> items,
            RowContext.SchemaLayout layout,
            List<RowContext> rows,
            ExprEvaluator evaluator,
            Transaction tx
    ) {
        List<ProjectedRow> projected = new ArrayList<>(rows.size());
        Expr[] exprs = bindItems(items, layout, evaluator);
        for (RowContext ctx : rows) {
            tx.getLimit().checkAt(projected.size());
            Value[] out = new Value[exprs.length];
            for (int i = 0; i < exprs.length; i++) {
                out[i] = evaluator.eval(exprs[i], ctx);
            }
            projected.add(new ProjectedRow(out, ctx, null));
        }
        return projected;
    }

    private static Expr[] bindItems(List<Statement.SelectItem> items, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        return items.stream().map(item -> binder.bind(item.expr())).toArray(Expr[]::new);
    }

    private static List<Expr> bindOrderBy(Statement.SelectStmt stmt, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        return stmt.orderBy().stream().map(item -> binder.bind(item.expr())).toList();
    }

    /**
     * @param sortExprs the expressions of ORDER BY, bound
     * @return the order of ORDER BY; rows it does not tell apart, all of them without ORDER BY, are equal
     */
    private Comparator<ProjectedRow> orderByComparator(
            Statement.SelectStmt stmt,
            List<QueryResult.ResultColumn> resultColumns,
            List<Expr> sortExprs,
            ExprEvaluator evaluator
    ) {
        Map<String, Integer> aliasToProjection = new HashMap<>();
        for (int i = 0; i < resultColumns.size(); i++) {
            aliasToProjection.put(resultColumns.get(i).label().toLowerCase(), i);
        }
        List<OrderKey> keys = new ArrayList<>(stmt.orderBy().size());
        for (Statement.OrderByItem item : stmt.orderBy()) {
            Long position = orderByPosition(item.expr());
            if (position != null && (position < 1 || position > resultColumns.size())) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "ORDER BY position " + position + " is not in select list");
            }
            int projected = position != null ? (int) (position - 1)
                    : item.expr() instanceof Expr.ColumnRef ref && ref.qualifier() == null
                    ? aliasToProjection.getOrDefault(ref.columnName().toLowerCase(), -1) : -1;
            keys.add(new OrderKey(projected, sortExprs.get(keys.size()), item.ascending(), item.nullsFirst()));
        }
        return (a, b) -> compareOrderBy(a, b, keys, evaluator);
    }

    /**
     * Locks a match of FOR UPDATE.
     * @param lockedTips rows locked so far; this one is added
     * @return the row as it is under the lock, or null when it is gone, skipped, there already or no longer a match
     */
    private RowContext lockMatch(
            Statement.SelectStmt stmt,
            TableMetadata meta,
            Transaction tx,
            ExprEvaluator evaluator,
            Set<RecordId> lockedTips,
            RecordId rid,
            RowContext row
    ) {
        SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid, stmt.lockWait());
        if (locked == null || !lockedTips.add(locked.rid())) {
            return null;
        }
        if (locked.rid().equals(rid)) {
            return row;
        }
        RowContext latest = new RowContext(row.getLayout(), RowCodec.decode(locked.rowBytes(), meta.getColumns()), evaluator.scope());
        return evaluator.evalBoolean(stmt.where(), latest) ? latest : null;
    }

    /**
     * Reads every match, then locks them in ORDER BY order until the first rowsNeeded of that order are locked.
     * @implNote a row that changed meanwhile goes to the place of its new values and stays locked even if not returned
     */
    private List<RowContext> lockFirstMatches(
            Statement.SelectStmt stmt,
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            ExprEvaluator evaluator,
            int rowsNeeded
    ) {
        List<RowContext> matches = new ArrayList<>();
        if (rowsNeeded == 0) {
            return matches;
        }
        List<LocatedRow> read = new ArrayList<>();
        forEachMatch(meta, tx, layout, stmt.where(), evaluator, null, false,
                match -> read.add(new LocatedRow(match.rid(), match.row())));
        List<Statement.SelectItem> items = stmt.orderBy().isEmpty() ? List.of() : expandSelectItems(stmt.items(), layout);
        List<ProjectedRow> projected = project(items, layout, read.stream().map(LocatedRow::row).toList(), evaluator, tx);
        List<LockCandidate> candidates = new ArrayList<>(read.size());
        for (int i = 0; i < read.size(); i++) {
            candidates.add(new LockCandidate(projected.get(i), read.get(i).rid(), i));
        }
        List<QueryResult.ResultColumn> columns = buildResultColumns(items, layout, evaluator.scope());
        Comparator<LockCandidate> order = Comparator
                .comparing(LockCandidate::row, orderByComparator(stmt, columns, bindOrderBy(stmt, layout, evaluator), evaluator))
                .thenComparingInt(LockCandidate::readOrder);
        tx.getLimit().check();
        candidates.sort(order);

        Set<RecordId> lockedTips = new HashSet<>();
        PriorityQueue<LockCandidate> changed = new PriorityQueue<>(order);
        int next = 0;
        while (matches.size() < rowsNeeded && (next < candidates.size() || !changed.isEmpty())) {
            tx.getLimit().check();
            if (!changed.isEmpty() && (next == candidates.size() || order.compare(changed.peek(), candidates.get(next)) < 0)) {
                matches.add(changed.poll().row().context());
                continue;
            }
            LockCandidate candidate = candidates.get(next++);
            RowContext row = candidate.row().context();
            RowContext latest = lockMatch(stmt, meta, tx, evaluator, lockedTips, candidate.rid(), row);
            if (latest == row) {
                matches.add(row);
            } else if (latest != null) {
                ProjectedRow latestRow = project(items, layout, List.of(latest), evaluator, tx).get(0);
                changed.add(new LockCandidate(latestRow, candidate.rid(), candidate.readOrder()));
            }
        }
        return matches;
    }

    /** @return OFFSET + LIMIT, or at least Integer.MAX_VALUE when every match has to be read */
    private static long rowsNeeded(Statement.SelectStmt stmt, ExprEvaluator evaluator) {
        boolean isBoundConstant = (stmt.limit() instanceof Expr.Literal || stmt.limit() instanceof Expr.Parameter)
                && (stmt.offset() == null || stmt.offset() instanceof Expr.Literal || stmt.offset() instanceof Expr.Parameter);
        if (!isBoundConstant) {
            return Integer.MAX_VALUE;
        }
        try {
            Integer offset = stmt.offset() == null ? null : rowBound(evaluator.eval(stmt.offset(), null));
            Integer limit = rowBound(evaluator.eval(stmt.limit(), null));
            return limit == null ? Integer.MAX_VALUE : (long) limit + (offset == null ? 0 : offset);
        } catch (SeonSqlException e) {
            // reported after the scan, behind the errors the scan itself may raise
            return Integer.MAX_VALUE;
        }
    }

    /**
     * Table columns ORDER BY sorts by, for a SELECT with LIMIT or OFFSET whose rows may be read in part or in another order.
     * @return null without LIMIT and OFFSET, when that could change rows, errors or sequence calls, or for a sort key that is no column
     */
    private List<IndexPlanner.SortKey> sortKeysOf(Statement.SelectStmt stmt, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if ((stmt.limit() == null && stmt.offset() == null) || stmt.distinct() || ExprEvaluator.containsNextValue(stmt)) {
            return null;
        }
        ErrorFreeCheck check = new ErrorFreeCheck(layout, layout.size(), evaluator);
        boolean isErrorFree = (stmt.where() == null || check.isCondition(stmt.where())) && stmt.items().stream().allMatch(item ->
                item.allColumns() ? !layout.getSlotsForQualifier(item.tableQualifier()).isEmpty() : check.typeOf(item.expr()) != null);
        if (!isErrorFree) {
            return null;
        }
        if (stmt.orderBy().isEmpty()) {
            return List.of();
        }
        List<Statement.SelectItem> items = expandSelectItems(stmt.items(), layout);
        Map<String, Expr> byLabel = new HashMap<>();
        List<QueryResult.ResultColumn> columns = buildResultColumns(items, layout, evaluator.scope());
        for (int i = 0; i < items.size(); i++) {
            byLabel.put(columns.get(i).label().toLowerCase(), items.get(i).expr());
        }
        List<IndexPlanner.SortKey> keys = new ArrayList<>();
        for (Statement.OrderByItem item : stmt.orderBy()) {
            Expr key = item.expr();
            Long position = orderByPosition(key);
            if (position != null) {
                key = position >= 1 && position <= items.size() ? items.get((int) (position - 1)).expr() : null;
            } else if (key instanceof Expr.ColumnRef ref && ref.qualifier() == null) {
                key = byLabel.getOrDefault(ref.columnName().toLowerCase(), key);
            }
            int slot = key instanceof Expr.ColumnRef ref ? layout.tryResolve(ref.qualifier(), ref.columnName()) : -1;
            if (slot < 0) {
                return null;
            }
            keys.add(new IndexPlanner.SortKey(layout.getSlots().get(slot).columnName(), item.ascending(), item.nullsFirst()));
        }
        return keys;
    }

    /**
     * @param sorted index to read in the order of, or null for any order
     * @return the first rowsNeeded matches, or null when reading every match is expected to be faster
     */
    private List<RowContext> readFirstMatches(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            ExprEvaluator evaluator,
            BitSet columns,
            IndexPlanner.Conditions conditions,
            int rowsNeeded,
            IndexPlanner.SortedScan sorted
    ) {
        IndexPlanner.IndexScan lookup = indexPlanner.plan(conditions, false);
        MatchReader reader = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, where, evaluator, columns);
        MatchCollector matches = new MatchCollector(reader, tx, rowsNeeded);
        if (sorted != null) {
            int spare = spareReads(sorted.tree());
            boolean isLookupSmall = lookup != null && lookup.countUpTo(spare) <= spare;
            if (!sorted.isReadable() || isLookupSmall || rowsNeeded > Math.max(MIN_SPARE_READS, sorted.tree().size() / 10)
                    || !matches.readInOrder(sorted.tree(), sorted.range(), sorted.isDescending(), spare)) {
                return null;
            }
            db.recordIndexHit();
            return matches.rows;
        }
        if (lookup != null) {
            db.recordIndexHit();
            matches.addAll(lookup.rids(), Integer.MAX_VALUE);
            return matches.rows;
        }
        for (int pageId : meta.getPageIds()) {
            tx.getLimit().check();
            matches.addPage(pageId);
            if (matches.isFull()) {
                return matches.rows;
            }
        }
        db.recordFullScan();
        return matches.rows;
    }

    /** @return rows that may be read in vain before giving up, small next to the scan that follows */
    private static int spareReads(BPlusTree tree) {
        return Math.max(MIN_SPARE_READS, tree.size() / 50);
    }

    /**
     * Answers COUNT(*) and MIN / MAX of plain columns, without WHERE, from indexes.
     * @return rows that give MIN / MAX the values the whole table gives, or null when every row has to be read
     */
    private List<RowContext> readForAggregates(
            Statement.SelectStmt stmt,
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            ExprEvaluator evaluator,
            BitSet columns
    ) {
        if (stmt.where() != null || !stmt.groupBy().isEmpty() || stmt.having() != null || stmt.distinct() || !stmt.orderBy().isEmpty()
                || stmt.items().stream().anyMatch(Statement.SelectItem::allColumns)) {
            return null;
        }
        List<Expr> nodes = new ArrayList<>();
        stmt.items().forEach(item -> ExprEvaluator.forEachNode(item.expr(), nodes::add));
        boolean isCounting = false;
        int columnRefs = 0;
        List<IndexPlanner.SortKey> ends = new ArrayList<>();
        for (Expr node : nodes) {
            if (node instanceof Expr.ColumnRef) {
                columnRefs++;
            } else if (node instanceof Expr.FunctionCall fn && ExprEvaluator.isAggregateFunction(fn.name())) {
                if (fn.star() && "COUNT".equalsIgnoreCase(fn.name())) {
                    isCounting = true;
                    continue;
                }
                boolean isMin = "MIN".equalsIgnoreCase(fn.name());
                int slot = (isMin || "MAX".equalsIgnoreCase(fn.name())) && !fn.distinct() && fn.args().size() == 1
                        && fn.args().get(0) instanceof Expr.ColumnRef ref
                        ? layout.tryResolve(ref.qualifier(), ref.columnName()) : -1;
                // equal DECIMAL or DOUBLE values may look different, and the scan returns the first of them
                if (slot < 0 || layout.getSlots().get(slot).type() == DataType.DECIMAL || layout.getSlots().get(slot).type() == DataType.DOUBLE) {
                    return null;
                }
                ends.add(new IndexPlanner.SortKey(layout.getSlots().get(slot).columnName(), isMin, null));
            } else if (!(node instanceof Expr.Literal || node instanceof Expr.Parameter || node instanceof Expr.Unary
                    || node instanceof Expr.Binary || node instanceof Expr.CastExpr || node instanceof Expr.FunctionCall)) {
                return null;
            }
        }
        // a column outside MIN / MAX takes its value from the first row of the scan
        if (columnRefs != ends.size()) {
            return null;
        }
        int entries = -1;
        if (isCounting) {
            entries = indexPlanner.countEntries(meta);
            // in this order: what changes in between leaves a version behind until this transaction ends
            if (entries < 0 || !db.getVersionStore().hasNoVersions(meta.getTableName())) {
                return null;
            }
        }
        IndexPlanner.Conditions conditions = new IndexPlanner.Conditions(meta, layout, null, evaluator);
        BPlusTree.KeyRange notNull = new BPlusTree.KeyRange(new IndexKey(Value.NULL), false, null, true);
        List<RowContext> rows = new ArrayList<>();
        for (IndexPlanner.SortKey end : ends) {
            IndexPlanner.SortedScan sorted = indexPlanner.planSorted(conditions, List.of(end));
            MatchReader reader = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, null, evaluator, columns);
            MatchCollector first = new MatchCollector(reader, tx, 1);
            if (sorted == null || !first.readInOrder(sorted.tree(), notNull, !end.ascending(), spareReads(sorted.tree()))) {
                return null;
            }
            rows.addAll(first.rows);
        }
        evaluator.setTableRowCount(entries);
        db.recordIndexHit();
        return rows;
    }

    private static final class MatchCollector {
        private final MatchReader reader;
        private final Transaction tx;
        private final int rowsNeeded;
        private final List<RowContext> rows = new ArrayList<>();
        private int rowsRead;

        MatchCollector(MatchReader reader, Transaction tx, int rowsNeeded) {
            this.reader = reader;
            this.tx = tx;
            this.rowsNeeded = rowsNeeded;
        }

        boolean isFull() {
            return rows.size() >= rowsNeeded;
        }

        /** @return false when spare rows were read in vain before enough matched */
        boolean readInOrder(BPlusTree tree, BPlusTree.KeyRange range, boolean isDescending, int spare) {
            int batchSize = Math.min(Math.max(rowsNeeded, 16), 256);
            BPlusTree.Batch batch = tree.read(range, null, isDescending, batchSize);
            while (true) {
                addAll(batch.rids(), rowsNeeded + spare);
                if (isFull() || (batch.isLast() && rowsRead < rowsNeeded + spare)) {
                    return true;
                }
                if (rowsRead >= rowsNeeded + spare) {
                    return false;
                }
                batch = tree.read(range, batch.last(), isDescending, batchSize);
            }
        }

        /** Stops once full or when maxReads rows were read in total. */
        void addAll(List<RecordId> rids, int maxReads) {
            for (int from = 0; from < rids.size() && !isFull() && rowsRead < maxReads; ) {
                tx.getLimit().check();
                int next = reader.loadRows(rids, from);
                rowsRead += next - from;
                from = next;
                addLoaded();
            }
        }

        void addPage(int pageId) {
            reader.loadPage(pageId);
            addLoaded();
        }

        private void addLoaded() {
            while (!isFull() && reader.next()) {
                rows.add(reader.row());
            }
        }
    }

    /**
     * AND conditions of WHERE by the step that can check them first: 0 the first table, i the i-th join.
     * Those that might fail stay together in one more element at the end, for the rows that pass all others.
     * @param joined every table of the statement in FROM order
     * @return null elements where there is no condition
     */
    private Expr[] splitWhereByJoin(Statement.SelectStmt stmt, TableMetadata baseMeta, RowContext.SchemaLayout joined, ExprEvaluator evaluator) {
        Expr[] byStep = new Expr[stmt.joins().size() + 2];
        if (stmt.where() == null) {
            return byStep;
        }
        List<ErrorFreeCheck> checks = new ArrayList<>();
        int width = baseMeta.getColumns().size();
        checks.add(new ErrorFreeCheck(joined, width, evaluator));
        for (Statement.JoinClause jc : stmt.joins()) {
            width += db.getCatalog().getTable(jc.table().tableName()).getColumns().size();
            checks.add(new ErrorFreeCheck(joined, width, evaluator));
        }
        List<Expr> conjuncts = new ArrayList<>();
        IndexPlanner.flattenAnd(stmt.where(), conjuncts);
        for (Expr conjunct : conjuncts) {
            int step = 0;
            while (step < checks.size() && !checks.get(step).isCondition(conjunct)) {
                step++;
            }
            byStep[step] = and(byStep[step], conjunct);
        }
        return byStep;
    }

    /** @return the condition that both hold; null stands for one that always does */
    private static Expr and(Expr a, Expr b) {
        return a == null ? b : b == null ? a : new Expr.Binary("AND", a, b);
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

    /** Rows that one join keeps, within the memory a join may use. */
    private static final class JoinOutput {
        private final RowContext.SchemaLayout layout;
        /** As it was written, to find an index and hash keys by. */
        private final Expr on;
        private final Expr boundOn;
        private final Expr boundWhere;
        private final ExprEvaluator evaluator;
        private final StatementLimit limit;
        private final boolean isFirstEnough;
        private final long maxBytes;
        private final long rowBytes;
        private final long maxRows;
        private final List<Value[]> rows = new ArrayList<>();
        private int steps;

        /**
         * @param on decides whether a pair matches, null when every pair does
         * @param where checked on each row the join would keep, a filled-in NULL row included; null for none
         * @param heldBytes estimated size of the joined rows this join reads from
         * @param isFirstEnough true when one row answers the query
         */
        JoinOutput(RowContext.SchemaLayout layout, Expr on, Expr where, ExprEvaluator evaluator, StatementLimit limit, long heldBytes,
                   boolean isFirstEnough) {
            this.layout = layout;
            this.on = on;
            ColumnBinder binder = new ColumnBinder(layout, evaluator);
            this.boundOn = binder.bind(on);
            this.boundWhere = binder.bind(where);
            this.evaluator = evaluator;
            this.limit = limit;
            this.isFirstEnough = isFirstEnough;
            long heap = Runtime.getRuntime().maxMemory();
            long maxMb = Long.getLong("seonsql.maxJoinMb", 0);
            this.maxBytes = maxMb > 0 ? Math.min(maxMb, Long.MAX_VALUE >> 20) << 20 : heap / 2;
            // references take 8 bytes once the heap is too large for compressed ones
            this.rowBytes = JOINED_ROW_BYTES + (heap < 32L << 30 ? 4L : 8L) * layout.size();
            this.maxRows = Math.max(0, maxBytes - heldBytes) / rowBytes;
        }

        /** For each row of an outer loop, which may have no pair to add. */
        void checkLimit() {
            limit.checkAt(++steps);
        }

        /** @return true when the pair matches, whether or not WHERE keeps it */
        boolean addIfMatching(Value[] left, Value[] right) {
            checkLimit();
            Value[] combined = concat(left, right);
            if (boundOn != null && !evaluator.evalBoolean(boundOn, new RowContext(layout, combined, evaluator.scope()))) {
                return false;
            }
            add(combined);
            return true;
        }

        void add(Value[] row) {
            if (boundWhere != null && !evaluator.evalBoolean(boundWhere, new RowContext(layout, row, evaluator.scope()))) {
                return;
            }
            if (rows.size() >= maxRows) {
                throw new SeonSqlException(SqlState.OUT_OF_MEMORY, "Join result is larger than the limit of " + (maxBytes >> 20)
                        + " MB; narrow the join conditions or raise -Dseonsql.maxJoinMb");
            }
            rows.add(row);
        }

        boolean isFull() {
            return isFirstEnough && !rows.isEmpty();
        }

        long usedBytes() {
            return rows.size() * rowBytes;
        }
    }

    private void executeJoin(
            JoinOutput output,
            List<Value[]> leftRows,
            TableMetadata rightMeta,
            MatchReader right,
            int leftWidth,
            Statement.JoinType joinType,
            Transaction tx,
            Statement.SelectStmt stmt,
            boolean isIndexUsable
    ) {
        if (isIndexUsable && executeIndexJoin(output, leftRows, rightMeta, right, leftWidth, joinType, tx)) {
            return;
        }

        List<Value[]> rightRows = new ArrayList<>();
        List<RecordId> ridsToLock = new ArrayList<>();
        for (int pageId : rightMeta.getPageIds()) {
            tx.getLimit().check();
            right.loadPage(pageId);
            while (right.next()) {
                if (stmt.forUpdate()) {
                    ridsToLock.add(right.rid());
                } else {
                    rightRows.add(right.values());
                }
            }
        }
        if (stmt.forUpdate()) {
            rightRows = lockRows(tx, rightMeta, ridsToLock, stmt.lockWait());
        }

        if (joinType == Statement.JoinType.RIGHT) {
            for (Value[] rr : rightRows) {
                output.checkLimit();
                boolean matched = false;
                for (Value[] lr : leftRows) {
                    matched |= output.addIfMatching(lr, rr);
                }
                if (!matched) {
                    output.add(concat(nullArray(leftWidth), rr));
                }
            }
            return;
        }

        EquiJoinKeys equi = extractEquiJoinKeys(output.on, output.layout, leftWidth);
        Map<Value, List<Value[]>> rightRowsByKey = new HashMap<>(equi == null ? 0 : rightRows.size() * 2);
        if (equi != null) {
            for (Value[] rr : rightRows) {
                output.checkLimit();
                Value key = rr[equi.rightIndex - leftWidth];
                if (!key.isNull()) {
                    rightRowsByKey.computeIfAbsent(key, k -> new ArrayList<>(2)).add(rr);
                }
            }
        }
        for (Value[] lr : leftRows) {
            // a NULL key is not in the map
            List<Value[]> candidates = equi == null ? rightRows : rightRowsByKey.getOrDefault(lr[equi.leftIndex], List.of());
            if (!joinLeftRow(output, lr, candidates, joinType, rightMeta.getColumns().size())) {
                return;
            }
        }
    }

    /** @return false when output needs no more rows */
    private static boolean joinLeftRow(
            JoinOutput output,
            Value[] left,
            List<Value[]> candidates,
            Statement.JoinType joinType,
            int rightWidth
    ) {
        output.checkLimit();
        boolean matched = false;
        for (Value[] right : candidates) {
            matched |= output.addIfMatching(left, right);
            if (output.isFull()) {
                return false;
            }
        }
        if (!matched && joinType == Statement.JoinType.LEFT) {
            output.add(concat(left, nullArray(rightWidth)));
        }
        return !output.isFull();
    }

    /** @return the current values of the rows without those deleted meanwhile */
    private List<Value[]> lockRows(Transaction tx, TableMetadata meta, List<RecordId> rids, Statement.LockWait wait) {
        List<Value[]> rows = new ArrayList<>(rids.size());
        for (RecordId rid : rids) {
            tx.getLimit().check();
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid, wait);
            if (locked != null) {
                rows.add(RowCodec.decode(locked.rowBytes(), meta.getColumns()));
            }
        }
        return rows;
    }

    /** @return false when there is no index for the join condition or every one would read too much of the right table */
    private boolean executeIndexJoin(
            JoinOutput output,
            List<Value[]> leftRows,
            TableMetadata rightMeta,
            MatchReader right,
            int leftWidth,
            Statement.JoinType joinType,
            Transaction tx
    ) {
        JoinMatches best = null;
        for (IndexPlanner.JoinLookup lookup : indexPlanner.planJoin(rightMeta, output.layout, leftWidth, output.on)) {
            int maxReads = lookup.tree().size() / INDEX_JOIN_RATIO;
            if (leftRows.size() > maxReads) {
                continue;
            }
            JoinMatches matches = findMatches(lookup, leftRows, best == null ? maxReads : best.found() - 1, tx);
            best = matches == null ? best : matches;
            // one row for each left row is as good as an index gets; the others need not be tried
            if (best != null && (lookup.isUnique() || best.found() <= leftRows.size())) {
                break;
            }
        }
        if (best == null) {
            return false;
        }
        List<IndexKey> leftKeys = best.leftKeys();
        Map<IndexKey, List<RecordId>> ridsByKey = best.ridsByKey();
        db.recordIndexHit();
        Map<IndexKey, List<Value[]>> rightRowsByKey = new HashMap<>();
        ridsByKey.forEach((key, rids) -> {
            tx.getLimit().check();
            List<Value[]> found = new ArrayList<>(rids.size());
            for (int next = 0; next < rids.size(); ) {
                next = right.loadRows(rids, next);
                while (right.next()) {
                    found.add(right.values());
                }
            }
            rightRowsByKey.put(key, found);
        });
        for (int i = 0; i < leftRows.size(); i++) {
            List<Value[]> candidates = leftKeys.get(i) == null ? List.of() : rightRowsByKey.get(leftKeys.get(i));
            if (!joinLeftRow(output, leftRows.get(i), candidates, joinType, rightMeta.getColumns().size())) {
                break;
            }
        }
        return true;
    }

    /** @return null when the index has more than maxReads entries for the left rows */
    private static JoinMatches findMatches(IndexPlanner.JoinLookup lookup, List<Value[]> leftRows, int maxReads, Transaction tx) {
        List<IndexKey> leftKeys = new ArrayList<>(leftRows.size());
        Map<IndexKey, List<RecordId>> ridsByKey = new HashMap<>();
        int found = 0;
        for (Value[] lr : leftRows) {
            tx.getLimit().checkAt(leftKeys.size());
            IndexKey key = lookup.keyFor(lr);
            leftKeys.add(key);
            if (key != null && !ridsByKey.containsKey(key)) {
                BPlusTree.KeyRange range = new BPlusTree.KeyRange(key, true, key, true);
                List<RecordId> rids = lookup.tree().read(range, null, false, maxReads + 1).rids();
                found += rids.size();
                if (found > maxReads) {
                    return null;
                }
                // the order a scan of the right table returns them in
                rids.sort(null);
                ridsByKey.put(key, rids);
            }
        }
        return new JoinMatches(leftKeys, ridsByKey, found);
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

    /** @return an aggregation to add the rows to while they are read, or null when that could change which error is raised */
    private static Aggregation planEarly(Statement.SelectStmt stmt, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        try {
            Aggregation planned = planAggregation(stmt, expandSelectItems(stmt.items(), layout), layout, evaluator);
            return planned.isAddSafe() ? planned : null;
        } catch (SeonSqlException | StackOverflowError e) {
            // raised again once the rows are read, behind the errors that reading them may raise
            return null;
        }
    }

    private static Aggregation planAggregation(
            Statement.SelectStmt stmt,
            List<Statement.SelectItem> expandedItems,
            RowContext.SchemaLayout layout,
            ExprEvaluator evaluator
    ) {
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
        return new Aggregation(stmt, groupExprs, expandedItems, layout, evaluator);
    }

    private static List<ProjectedRow> projectGroups(Aggregation aggregation, ExprEvaluator evaluator, Transaction tx) {
        List<ProjectedRow> projected = new ArrayList<>();
        int groupsRead = 0;
        for (Aggregation.Group group : aggregation.groups()) {
            tx.getLimit().checkAt(++groupsRead);
            if (aggregation.having() != null) {
                Value hv = evaluator.evalAggregateExpr(aggregation.having(), group);
                if (hv.isNull() || !hv.asBoolean()) {
                    continue;
                }
            }
            Value[] out = new Value[aggregation.items().size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = evaluator.evalAggregateExpr(aggregation.items().get(i), group);
            }
            projected.add(new ProjectedRow(out, group.first(), group));
        }
        return projected;
    }

    private static int compareOrderBy(
            ProjectedRow a,
            ProjectedRow b,
            List<OrderKey> keys,
            ExprEvaluator evaluator
    ) {
        for (OrderKey item : keys) {
            Value va = evalOrderKey(a, item, evaluator);
            Value vb = evalOrderKey(b, item, evaluator);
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

    private static Value evalOrderKey(ProjectedRow pr, OrderKey key, ExprEvaluator evaluator) {
        if (key.projected() >= 0) {
            return pr.values[key.projected()];
        }
        return pr.group != null ? evaluator.evalAggregateExpr(key.expr(), pr.group) : evaluator.eval(key.expr(), pr.context);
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

    private static List<Statement.SelectItem> expandSelectItems(List<Statement.SelectItem> items, RowContext.SchemaLayout layout) {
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

    /**
     * Reads a page at a time and passes on each row WHERE holds for before it evaluates the next one.
     * @param columns that onMatch needs of a row, null for all
     * @param isUniqueKeySet the caller writes unique keys row by row, so the row order must not change
     * @param onMatch gets the reader at the match and returns false to stop; row and values may be kept, the reader not
     */
    private void forEachMatch(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            ExprEvaluator evaluator,
            BitSet columns,
            boolean isUniqueKeySet,
            Predicate<MatchReader> onMatch
    ) {
        IndexPlanner.IndexScan scan = where == null
                ? null
                : indexPlanner.plan(new IndexPlanner.Conditions(meta, layout, where, evaluator), isUniqueKeySet);
        MatchReader matches = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, where, evaluator, columns);
        if (scan == null) {
            db.recordFullScan();
            for (int pageId : meta.getPageIds()) {
                tx.getLimit().check();
                matches.loadPage(pageId);
                while (matches.next()) {
                    if (!onMatch.test(matches)) {
                        return;
                    }
                }
            }
            return;
        }
        db.recordIndexHit();
        List<RecordId> rids = scan.rids();
        for (int next = 0; next < rids.size(); ) {
            tx.getLimit().check();
            next = matches.loadRows(rids, next);
            while (matches.next()) {
                if (!onMatch.test(matches)) {
                    return;
                }
            }
        }
    }

    /**
     * Same as forEachMatch for an onMatch that locks the row: every page is read before the first lock.
     * @implNote reading between locks stretches the time they are gathered in, and with it deadlocks between statements
     */
    private void forEachMatchToLock(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            ExprEvaluator evaluator,
            boolean isUniqueKeySet,
            BiPredicate<RecordId, RowContext> onMatch
    ) {
        // what WHERE does to sequences and locks must stay in turn with what onMatch does to them
        if (ExprEvaluator.containsNextValue(where) || needsWriter(where)) {
            forEachMatch(meta, tx, layout, where, evaluator, null, isUniqueKeySet, match -> onMatch.test(match.rid(), match.row()));
            return;
        }
        List<LocatedRow> located = new ArrayList<>();
        RuntimeException failure = null;
        try {
            forEachMatch(meta, tx, layout, where, evaluator, null, isUniqueKeySet,
                    match -> located.add(new LocatedRow(match.rid(), match.row())));
        } catch (RuntimeException e) {
            // the rows before the failing one may raise an error of their own, which comes first
            failure = e;
        }
        for (LocatedRow lr : located) {
            // also ends here when that failure is the limit
            tx.getLimit().check();
            if (!onMatch.test(lr.rid(), lr.row())) {
                return;
            }
        }
        if (failure != null) {
            throw failure;
        }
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
            VisibleRows rows = db.openRows(meta, snap);
            Map<String, BPlusTree> indexes = db.getIndexesForTable(meta.getTableName());
            for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
                if (def.getColumns().size() == 1 && def.getColumns().get(0).equalsIgnoreCase(colName)) {
                    BPlusTree tree = indexes.get(def.getName().toLowerCase());
                    if (tree != null) {
                        IndexKey key = new IndexKey(val);
                        BPlusTree.KeyRange range = new BPlusTree.KeyRange(key, true, key, true);
                        BPlusTree.Batch batch = null;
                        do {
                            tx.getLimit().check();
                            batch = tree.read(range, batch == null ? null : batch.last(), false, 64);
                            for (int next = 0; next < batch.rids().size(); ) {
                                next = rows.loadRows(batch.rids(), next);
                                if (findValue(meta, rows, colIdx, val, tx, lockShared)) {
                                    return true;
                                }
                            }
                        } while (!batch.isLast());
                        return false;
                    }
                }
            }
            for (int pageId : meta.getPageIds()) {
                tx.getLimit().check();
                rows.loadPage(pageId);
                if (findValue(meta, rows, colIdx, val, tx, lockShared)) {
                    return true;
                }
            }
            return false;
        } finally {
            db.getTransactionManager().releaseSnapshot(snap);
        }
    }

    /** @return true when one of the rows just loaded has the value and, with lockShared, is locked and still there */
    private boolean findValue(TableMetadata meta, VisibleRows rows, int colIdx, Value val, Transaction tx, boolean lockShared) {
        while (rows.next()) {
            Value v = rows.row().value(colIdx);
            if (v.isNull() || v.compareTo(val) != 0) {
                continue;
            }
            if (!lockShared) {
                return true;
            }
            RecordId rid = rows.rid();
            db.acquireRowLock(tx, meta.getTableName(), rid, RowLockMode.SHARED);
            // Re-check latest committed state after acquiring SHARED row lock so concurrent parent DELETE cannot race
            var latest = MvccVersionStore.latestCommittedOrSelf(
                    db.getVersionStore().getHead(meta.getTableName(), rid), tx.getTxId(), db.getTransactionManager());
            if (latest == null || !latest.deleted()) {
                return true;
            }
        }
        return false;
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
            return ColumnAssignment.assign(Value.ofTimestamp(LocalDateTime.now()), col);
        }
        if ("CURRENT_DATE".equalsIgnoreCase(lit)) {
            return ColumnAssignment.assign(Value.ofDate(LocalDate.now()), col);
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

    /** CHECK constraints of one table for one statement; each is read when the first row reaches it. */
    private static final class RowChecks {
        private final TableMetadata meta;
        private final List<CheckConstraint> checks;
        private final ExprEvaluator evaluator;
        /** Filled by the second row, as binding does not pay off for one. */
        private final Expr[] bound;
        private RowContext.SchemaLayout layout;
        private boolean isFirstRow = true;

        RowChecks(TableMetadata meta, List<CheckConstraint> checks, ExprEvaluator evaluator) {
            this.meta = meta;
            this.checks = checks;
            this.evaluator = evaluator;
            this.bound = new Expr[checks.size()];
        }

        /** @throws SeonSqlException 23514 when a check is FALSE; UNKNOWN passes */
        void validate(Value[] row) {
            if (bound.length == 0) {
                return;
            }
            if (layout == null) {
                // CHECK text qualifies columns by the table name, which the alias of a statement hides
                layout = new RowContext.SchemaLayout();
                layout.addTable(meta.getTableName(), null, meta.getColumns());
            }
            RowContext context = new RowContext(layout, row);
            for (int i = 0; i < bound.length; i++) {
                Expr check = bound[i];
                if (check == null) {
                    check = checkExpr(checks.get(i).sqlText());
                    if (!isFirstRow) {
                        check = new ColumnBinder(layout, evaluator).bind(check);
                        bound[i] = check;
                    }
                }
                Value v = evaluator.eval(check, context);
                if (!v.isNull() && !v.asBoolean()) {
                    throw new SeonSqlException(SqlState.CHECK_VIOLATION,
                            "Check constraint " + checks.get(i).name() + " violated on table " + meta.getTableName());
                }
            }
            isFirstRow = false;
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
        for (com.seon.seonsql.catalog.SequenceMetadata seq : db.getCatalog().getAllSequences()) {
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

    private static Value[] concat(Value[] a, Value[] b) {
        Value[] res = new Value[a.length + b.length];
        System.arraycopy(a, 0, res, 0, a.length);
        System.arraycopy(b, 0, res, a.length, b.length);
        return res;
    }

    private static Value[] nullArray(int len) {
        Value[] arr = new Value[len];
        Arrays.fill(arr, Value.NULL);
        return arr;
    }

    private record LocatedRow(RecordId rid, RowContext row) {
    }

    /** @param readOrder place among the rows read, which orders those ORDER BY leaves tied */
    private record LockCandidate(ProjectedRow row, RecordId rid, int readOrder) {
    }

    private record PendingUpdate(SeonDatabase.LockedRow locked, Value[] oldValues, Value[] newValues) {
    }

    private record PendingDelete(SeonDatabase.LockedRow locked, Value[] oldValues) {
    }

    /** One assignment of an UPDATE; slot is -1 for an unknown column, which fails when a row is updated. */
    private record BoundSet(String columnName, int slot, Expr value) {
    }

    /** @param projected place in the select list the value comes from, or -1 to evaluate expr */
    private record OrderKey(int projected, Expr expr, boolean ascending, Boolean nullsFirst) {
    }

    private record EquiJoinKeys(int leftIndex, int rightIndex) {
    }

    /** What an index has for the left rows of a join; a key is null where no right row can match. */
    private record JoinMatches(List<IndexKey> leftKeys, Map<IndexKey, List<RecordId>> ridsByKey, int found) {
    }

    private record ProjectedRow(Value[] values, RowContext context, Aggregation.Group group) {
    }
}

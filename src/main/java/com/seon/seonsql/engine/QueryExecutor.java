package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.CheckConstraint;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.engine.ForeignKeys.FkScope;
import com.seon.seonsql.engine.ForeignKeys.IncomingKey;
import com.seon.seonsql.engine.ForeignKeys.KeyLookup;
import com.seon.seonsql.engine.ForeignKeys.OutgoingKey;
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
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

public final class QueryExecutor {
    private static final int MAX_CHECK_TEXT = 8192;
    private static final int MIN_SPARE_READS = 100;
    /** An index join reads at most one in this many rows of the right table; past that one scan is cheaper. */
    private static final int INDEX_JOIN_RATIO = 10;
    /** Estimated memory of one row a join keeps, without its cells: the array, its list entry and its RowContext. */
    private static final int JOINED_ROW_BYTES = 64;
    /** Parsed CHECK text; parsing is pure, so the cache is shared by every database. */
    private static final Map<String, Expr> CHECK_EXPRS = new ConcurrentHashMap<>();

    /** What the caller of a SELECT makes of its rows. */
    enum Wanted {
        ALL,
        /** All, in an order that no condition added to WHERE changes. */
        ALL_IN_HEAP_ORDER,
        /** Only whether there is one, so scanning may stop at the first match. */
        ANY_ROW
    }

    final SeonDatabase db;
    final IndexPlanner indexPlanner;

    public QueryExecutor(SeonDatabase db) {
        this.db = db;
        this.indexPlanner = new IndexPlanner(db);
    }

    public QueryResult executeSql(String sql, Transaction tx, List<Value> params) {
        Statement stmt = SqlParser.parse(sql);
        return execute(stmt, tx, params == null ? Collections.emptyList() : params);
    }

    public QueryResult execute(Statement stmt, Transaction tx, List<Value> params) {
        TableMetadata temporary = db.tempTables.targetOf(stmt);
        boolean isDml = temporary == null && (stmt instanceof Statement.InsertStmt || stmt instanceof Statement.UpdateStmt
                || stmt instanceof Statement.DeleteStmt || stmt instanceof Statement.MergeStmt);
        tx.getLimit().check();
        if (isDml) {
            // ahead of the snapshot: a statement that waits here must not keep old row versions needed
            db.ensureDmlWriter(tx);
        }
        db.beginStatement(tx);
        boolean success = false;
        try {
            QueryResult result = temporary == null ? dispatch(stmt, tx, params)
                    : TempTables.execute(temporary, stmt, this, tx, params);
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
        if (stmt instanceof Statement.MergeStmt s) {
            return executeMerge(s, tx, params);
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
    static boolean needsWriter(Statement.SelectStmt s) {
        return s.forUpdate() || hasLockingSubquery(s);
    }

    /** Same as needsWriter for what a derived table reads; null is a table. */
    static boolean isLocking(Statement.QuerySource source) {
        return switch (source) {
            case null -> false;
            case Statement.SelectStmt s -> needsWriter(s);
            case Statement.SetOperation o -> o.inputs().stream().anyMatch(QueryExecutor::isLocking);
            case Statement.RowValues v -> v.rows().stream().anyMatch(row -> row.stream().anyMatch(QueryExecutor::needsWriter));
        };
    }

    private static boolean hasLockingSubquery(Statement.SelectStmt s) {
        if (s.hasDerivedTable() && (isLocking(s.from().source())
                || s.joins().stream().anyMatch(join -> isLocking(join.table().source())))) {
            return true;
        }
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
            case Expr.BoundCall b -> needsWriter(b.call());
            case Expr.OrderedCall o -> needsWriter(o.call()) || o.orderBy().stream().anyMatch(item -> needsWriter(item.expr()));
            case Expr.WindowCall w -> w.inputs().stream().anyMatch(QueryExecutor::needsWriter);
            case Expr.Quantified q -> needsWriter(q.expr()) || needsWriter(q.subquery());
            case Expr.Row r -> r.items().stream().anyMatch(QueryExecutor::needsWriter);
        };
    }

    private QueryResult executeCreateTable(Statement.CreateTableStmt stmt, Transaction tx) {
        if (stmt.isTemporary()) {
            return db.tempTables.create(stmt, db, tx);
        }
        db.acquireWriteLock(tx, stmt.tableName());
        if (db.getCatalog().hasTable(stmt.tableName()) || db.tempTables.find(stmt.tableName()) != null) {
            if (stmt.ifNotExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Table already exists: " + stmt.tableName());
        }
        List<String> constrained = new ArrayList<>(stmt.primaryKeyColumns());
        stmt.uniqueConstraints().forEach(u -> constrained.addAll(u.columns()));
        stmt.foreignKeys().forEach(fk -> constrained.addAll(fk.getColumnNames()));
        Map<String, String> declaredNames = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        stmt.columns().forEach(c -> declaredNames.put(c.getName(), c.getName()));
        for (String col : constrained) {
            if (!declaredNames.containsKey(col)) {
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
            indexes.add(new IndexDefinition(name, stmt.tableName(), uq.columns().stream().map(declaredNames::get).toList(), true));
        }
        TableMetadata meta = new TableMetadata(stmt.tableName(), stmt.columns(),
                stmt.primaryKeyColumns().stream().map(declaredNames::get).toList(), List.of(), indexes, List.of(), 0L);
        for (ForeignKeyDefinition fk : stmt.foreignKeys()) {
            TableMetadata parent = null;
            if (fk.getReferencedTable().equalsIgnoreCase(stmt.tableName())) {
                parent = meta;
            } else if (db.getCatalog().hasTable(fk.getReferencedTable())) {
                parent = db.getCatalog().getTable(fk.getReferencedTable());
            }
            meta.addForeignKey(resolveForeignKey(fk, meta, parent));
        }
        for (CheckConstraint chk : stmt.checks()) {
            meta.addCheck(prepareCheck(stmt.tableName(), stmt.columns(), meta.getChecks(), chk));
        }
        for (ColumnDefinition col : stmt.columns()) {
            resolveDefaultValue(col);
        }
        // validate any forward-referenced foreign keys from tables created before this parent
        for (TableMetadata existing : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition incoming : existing.getForeignKeys()) {
                if (incoming.getReferencedTable().equalsIgnoreCase(meta.getTableName())) {
                    requireReferencedKey(incoming, meta);
                }
            }
        }
        db.beforeCatalogChange(tx, meta.getTableName());
        db.getCatalog().registerTable(meta);
        db.registerTableRuntime(meta);
        return QueryResult.ofUpdate(0);
    }

    private QueryResult executeDropTable(Statement.DropTableStmt stmt, Transaction tx) {
        if (db.tempTables.drop(stmt.tableName())) {
            return QueryResult.ofUpdate(0);
        }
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
        db.tempTables.refuse(stmt.tableName());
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
                List<String> columns = meta.declaredNames(stmt.constraintColumns());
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
                IndexDefinition def = new IndexDefinition(idxName, meta.getTableName(), columns, true);
                BPlusTree tree = db.buildIndex(meta, def);
                meta.addIndex(def);
                db.getIndexesForTable(meta.getTableName()).put(idxName.toLowerCase(), tree);
            }
            case ADD_PRIMARY_KEY -> {
                if (!meta.getPrimaryKeyColumns().isEmpty()) {
                    throw new SeonSqlException(SqlState.INVALID_TABLE_DEFINITION, "Table " + meta.getTableName() + " already has a primary key");
                }
                List<String> pkCols = meta.declaredNames(stmt.constraintColumns());
                for (TableHeap.HeapRow hr : db.scanLive(meta)) {
                    Value[] values = RowCodec.decode(hr.data(), meta.getColumns());
                    for (String col : pkCols) {
                        if (values[meta.getColumnIndex(col)].isNull()) {
                            throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "Cannot add a primary key: column \"" + col + "\" contains NULL values");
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

    /**
     * CASCADE is not supported, so a drop that leaves a foreign key without a unique target is refused.
     * @throws SeonSqlException 2BP01 when indexName is the last unique key on the columns a foreign key references
     */
    private void requireNoDependentForeignKey(TableMetadata meta, String indexName) {
        IndexDefinition dropped = meta.getIndexes().stream()
                .filter(i -> i.getName().equalsIgnoreCase(indexName))
                .findFirst()
                .orElse(null);
        if (dropped == null || !dropped.isUnique()) {
            return;
        }
        boolean stillUnique = db.collectEffectiveIndexes(meta).stream()
                .anyMatch(d -> !d.getName().equalsIgnoreCase(indexName) && d.isUnique() && d.hasExactly(dropped.getColumns()));
        if (stillUnique) {
            return;
        }
        for (TableMetadata child : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition fk : child.getForeignKeys()) {
                if (fk.getReferencedTable().equalsIgnoreCase(meta.getTableName()) && dropped.hasExactly(fk.referencedColumnsIn(meta))) {
                    throw new SeonSqlException(SqlState.DEPENDENT_OBJECTS_EXIST, "Cannot drop " + indexName + " on "
                            + meta.getTableName() + " because foreign key " + fk.nameIn(child.getTableName()) + " of "
                            + child.getTableName() + " references it");
                }
            }
        }
    }

    /**
     * Checks a new foreign key and names its columns as their tables declare them.
     * @param parent null while it does not exist; its columns are then checked when it is created
     * @throws SeonSqlException 42830 when the columns do not pair up, or as requireReferencedKey
     */
    private ForeignKeyDefinition resolveForeignKey(ForeignKeyDefinition fk, TableMetadata child, TableMetadata parent) {
        db.tempTables.refuse(fk.getReferencedTable());
        List<String> referenced = fk.getReferencedColumns();
        for (List<String> columns : List.of(fk.getColumnNames(), referenced)) {
            if (columns.stream().map(String::toLowerCase).distinct().count() < columns.size()) {
                throw new SeonSqlException(SqlState.INVALID_FOREIGN_KEY,
                        "A foreign key to " + fk.getReferencedTable() + " names a column twice: " + String.join(", ", columns));
            }
        }
        if (parent != null) {
            requireReferencedKey(fk, parent);
            List<String> target = parent.declaredNames(fk.referencedColumnsIn(parent));
            // a primary key never changes, so it needs no names in the catalog
            referenced = target.equals(parent.getPrimaryKeyColumns()) ? List.of() : target;
        } else if (!referenced.isEmpty()) {
            requireSameCount(fk, referenced);
        }
        return fk.withColumns(child.declaredNames(fk.getColumnNames()), referenced);
    }

    /**
     * @throws SeonSqlException 42703 for an unknown referenced column, 42830 when their number differs from that of
     *         the referencing ones or they are not the columns of a PK or UNIQUE key in any order
     */
    private void requireReferencedKey(ForeignKeyDefinition fk, TableMetadata parent) {
        List<String> target = fk.referencedColumnsIn(parent);
        for (String col : target) {
            if (parent.getColumnIndex(col) < 0) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Referenced column not found: " + parent.getTableName() + "." + col);
            }
        }
        requireSameCount(fk, target);
        if (db.collectEffectiveIndexes(parent).stream().noneMatch(def -> def.isUnique() && def.hasExactly(target))) {
            throw new SeonSqlException(SqlState.INVALID_FOREIGN_KEY, "There is no primary key or unique constraint on referenced column "
                    + parent.getTableName() + "." + String.join(", ", target));
        }
    }

    private static void requireSameCount(ForeignKeyDefinition fk, List<String> referenced) {
        if (referenced.size() != fk.getColumnNames().size()) {
            throw new SeonSqlException(SqlState.INVALID_FOREIGN_KEY,
                    "Number of referencing and referenced columns disagree for a foreign key to " + fk.getReferencedTable());
        }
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
                    "Cannot add column \"" + col.getName() + "\": it is NOT NULL without a DEFAULT but the table has rows");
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
     * Changes a length, the digits of a TIME, or a VARCHAR that 3.1.0 made for bytes to BINARY.
     * Types with the same storage (uuid, enum, text) count as VARCHAR.
     * @throws SeonSqlException 0A000 for another type, precision or value of a foreign key, 22001 for a value too long
     */
    private void alterColumnType(TableMetadata meta, ColumnDefinition requested) {
        ColumnDefinition old = meta.getColumn(requested.getName());
        DataType type = requested.getType();
        boolean isToBytes = old.getType() == DataType.VARCHAR && type == DataType.BINARY;
        boolean isSamePrecision = old.getPrecision() == requested.getPrecision() && old.getScale() == requested.getScale();
        if ((old.getType() != type && !isToBytes) || (type == DataType.DECIMAL && !isSamePrecision)) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "Cannot change the type of column " + meta.getTableName() + "." + old.getName() + " from " + old.getType()
                            + " to " + type);
        }
        int idx = meta.getColumnIndex(old.getName());
        int max = requested.getLength();
        if (isToBytes) {
            // the rows get the bytes that the text stands for, a new row gets the ones of its characters
            Value text = resolveDefaultValue(old);
            if (!text.isNull() && Value.coerce(text, type).compareTo(Value.ofOwnBytes(text.asBytes())) != 0) {
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Cannot change the type of column " + meta.getTableName() + "."
                        + old.getName() + ", as its DEFAULT '" + text + "' would become other bytes than in the existing rows; drop the DEFAULT first");
            }
        }
        boolean isRewritten = isToBytes || type == DataType.TIME && requested.getScale() < old.getScale();
        UnaryOperator<Value> converted = isToBytes ? v -> Value.ofOwnBytes(v.asBytes()) : v -> v.roundedTime(requested.getScale());
        if (isRewritten || max > 0 && (old.getLength() == 0 || max < old.getLength())) {
            Predicate<String> isThis = old.getName()::equalsIgnoreCase;
            boolean isKey = isRewritten && db.getCatalog().getAllTables().stream().anyMatch(t -> t.getForeignKeys().stream()
                    .anyMatch(fk -> t == meta && fk.getColumnNames().stream().anyMatch(isThis)
                            || fk.getReferencedTable().equalsIgnoreCase(meta.getTableName())
                            && fk.referencedColumnsIn(meta).stream().anyMatch(isThis)));
            for (TableHeap.HeapRow hr : db.scanLive(meta)) {
                Value v = RowCodec.decode(hr.data(), meta.getColumns())[idx];
                if (v.isNull()) {
                    continue;
                }
                byte[] bytes = type == DataType.BINARY ? v.asBytes() : null;
                if (max > 0 && (bytes == null ? v.asString().codePointCount(0, v.asString().length()) : bytes.length) > max) {
                    throw new SeonSqlException(SqlState.VALUE_TOO_LONG, "An existing value is too long for column "
                            + old.getName() + " " + type.getSqlName() + "(" + max + ")");
                }
                // the other side of the key keeps its values
                if (isKey && v.compareTo(converted.apply(v)) != 0) {
                    throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Cannot change the type of column "
                            + meta.getTableName() + "." + old.getName() + ", part of a foreign key, as it would change '" + v + "'");
                }
            }
        }
        List<ColumnDefinition> oldColumns = List.copyOf(meta.getColumns());
        meta.replaceColumn(new ColumnDefinition(old.getName(), type, old.isNullable(), old.isPrimaryKey(),
                old.isAutoIncrement(), old.isUnique(), old.getDefaultLiteral(), max, requested.getPrecision(), requested.getScale()));
        if (isRewritten) {
            db.rewriteRows(meta, row -> {
                Value[] values = RowCodec.decode(row, oldColumns);
                if (!values[idx].isNull()) {
                    values[idx] = converted.apply(values[idx]);
                }
                return RowCodec.encode(values, meta.getColumns());
            });
        }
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
                boolean ownColumn = other == meta && fk.getColumnNames().stream().anyMatch(name::equalsIgnoreCase);
                boolean referenced = fk.getReferencedTable().equalsIgnoreCase(table)
                        && fk.referencedColumnsIn(meta).stream().anyMatch(name::equalsIgnoreCase);
                if (ownColumn || referenced) {
                    dependents.add("foreign key " + other.getTableName() + "." + String.join(", ", fk.getColumnNames()));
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
        TableMetadata parent = db.getCatalog().getTable(fk.getReferencedTable());
        ForeignKeyDefinition resolved = resolveForeignKey(fk, meta, parent);
        OutgoingKey key = db.foreignKeys().lookUp(meta, resolved);
        for (TableHeap.HeapRow hr : db.scanLive(meta)) {
            Value[] row = RowCodec.decode(hr.data(), meta.getColumns());
            if (isKeyOnlyIn(row, null, key.columns())
                    && !existsKey(key.parent(), key.parent().keyFrom(row, key.columns()), tx, false)) {
                throw foreignKeyViolation(key, row);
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

    private QueryResult executeCreateIndex(Statement.CreateIndexStmt stmt, Transaction tx) {
        db.tempTables.refuse(stmt.tableName());
        db.acquireWriteLock(tx, stmt.tableName());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        boolean exists = meta.getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase(stmt.indexName()));
        if (exists) {
            if (stmt.ifNotExists()) {
                return QueryResult.ofUpdate(0);
            }
            throw new SeonSqlException(SqlState.DUPLICATE_INDEX, "Index already exists: " + stmt.indexName());
        }
        IndexDefinition idxDef = new IndexDefinition(stmt.indexName(), meta.getTableName(), meta.declaredNames(stmt.columns()), stmt.unique());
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
        if (stmt.source() == null) {
            db.acquireStatementReadLock(tx, stmt.tableName());
        } else {
            Set<String> lockOrder = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            lockOrder.add(stmt.tableName());
            DerivedSelect.addTables(stmt.source(), lockOrder, db);
            lockOrder.forEach(table -> db.acquireStatementReadLock(tx, table));
        }
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        RowInserter inserter = new RowInserter(meta, tx, new ExprEvaluator(this, tx, params));
        int[] targets = insertTargets(meta, stmt.columns());
        int remaining;
        if (stmt.source() != null) {
            List<Value[]> rows = readInsertSource(stmt.source(), targets.length, tx, params, ExprEvaluator.StatementCache.NO_LIMIT);
            remaining = rows.size();
            for (Value[] row : rows) {
                tx.getLimit().check();
                inserter.insert(inserter.rowOf(targets, row), --remaining == 0);
            }
            return QueryResult.ofUpdate(rows.size(), inserter.generatedKeys);
        }
        remaining = stmt.rows().size();
        for (List<Expr> rowExprs : stmt.rows()) {
            tx.getLimit().check();
            if (!rowExprs.isEmpty() && rowExprs.size() != targets.length) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match value count");
            }
            inserter.insert(inserter.rowOf(targets, rowExprs, null), --remaining == 0);
        }
        return QueryResult.ofUpdate(stmt.rows().size(), inserter.generatedKeys);
    }

    /**
     * Reads every row an INSERT .. SELECT stores, before the first of them is stored.
     * @param maxBytes memory the rows may take before 53200, only for a temporary table; else NO_LIMIT
     * @throws SeonSqlException 42000 when source does not have columnCount columns, also without a row
     */
    List<Value[]> readInsertSource(Statement.SelectStmt source, int columnCount, Transaction tx, List<Value> params, long maxBytes) {
        QueryResult found = executeSelect(source, tx, params, null, new ExprEvaluator.StatementCache(maxBytes), Wanted.ALL);
        if (found.getColumns().size() != columnCount) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match: INSERT names " + columnCount
                    + ", the query returns " + found.getColumns().size());
        }
        return found.getRows();
    }

    /** @return the slots of the columns INSERT names, or of all when it names none */
    private static int[] insertTargets(TableMetadata meta, List<String> columns) {
        int[] targets = new int[columns.isEmpty() ? meta.getColumns().size() : columns.size()];
        for (int i = 0; i < targets.length; i++) {
            targets[i] = columns.isEmpty() ? i : meta.getColumnIndex(columns.get(i));
            if (targets[i] < 0) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + columns.get(i));
            }
        }
        return targets;
    }

    /** Stores the new rows of one statement. */
    private final class RowInserter {
        private final TableMetadata meta;
        private final List<ColumnDefinition> columns;
        private final Transaction tx;
        private final ExprEvaluator evaluator;
        private final RowChecks checks;
        private final List<OutgoingKey> foreignKeys;
        private final List<Value[]> inserted = new ArrayList<>();
        final List<Value> generatedKeys = new ArrayList<>();

        RowInserter(TableMetadata meta, Transaction tx, ExprEvaluator evaluator) {
            this.meta = meta;
            this.columns = meta.getColumns();
            this.tx = tx;
            this.evaluator = evaluator;
            this.checks = new RowChecks(meta, meta.getChecks(), evaluator);
            this.foreignKeys = db.foreignKeys().outgoing(meta);
        }

        /** @return a row of the table, with null where insert has to find the value */
        Value[] rowOf(int[] targets, List<Expr> exprs, RowContext context) {
            Value[] row = new Value[columns.size()];
            for (int i = 0; i < exprs.size(); i++) {
                Expr expr = exprs.get(i);
                row[targets[i]] = expr instanceof Expr.DefaultExpr ? null
                        : ColumnAssignment.assign(evaluator.eval(expr, context), columns.get(targets[i]));
            }
            return row;
        }

        Value[] rowOf(int[] targets, Value[] values) {
            Value[] row = new Value[columns.size()];
            for (int i = 0; i < targets.length; i++) {
                row[targets[i]] = ColumnAssignment.assign(values[i], columns.get(targets[i]));
            }
            return row;
        }

        /** @param isLast true to check the keys to the table itself, as a row may reference itself or a later one */
        RecordId insert(Value[] row, boolean isLast) {
            long explicitId = 0;
            for (int i = 0; i < row.length; i++) {
                ColumnDefinition col = columns.get(i);
                if (row[i] == null || (col.isAutoIncrement() && row[i].isNull())) {
                    if (col.isAutoIncrement()) {
                        long nextId = db.nextAutoIncrement(tx, meta);
                        row[i] = col.getType() == DataType.INT ? Value.ofInt(toIntIdentity(nextId)) : Value.ofBigInt(nextId);
                        generatedKeys.add(row[i]);
                    } else if (col.getDefaultLiteral() != null) {
                        row[i] = resolveDefaultValue(col);
                    } else {
                        row[i] = Value.ofNull(col.getType());
                    }
                } else if (col.isAutoIncrement()) {
                    explicitId = Math.max(explicitId, row[i].asLong());
                    generatedKeys.add(row[i]);
                }
                if (!col.isNullable() && row[i].isNull()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column \"" + col.getName() + "\"");
                }
            }
            checks.validate(row);
            validateForeignKeys(foreignKeys, FkScope.OTHER_TABLES, row, null, tx);
            RecordId rid = db.insertRow(tx, meta, row);
            if (!foreignKeys.isEmpty()) {
                inserted.add(row);
            }
            if (isLast) {
                for (Value[] earlier : inserted) {
                    validateForeignKeys(foreignKeys, FkScope.SELF, earlier, null, tx);
                }
            }
            // last, because a refused row must not use up the numbers below its own
            if (explicitId > 0) {
                db.advanceAutoIncrement(tx, meta, explicitId);
            }
            return rid;
        }
    }

    private record ActionReach(TableMetadata table, boolean isDelete) {
    }

    /**
     * Acquires shared table locks on the target table and every table its ON DELETE / ON UPDATE actions can touch,
     * keeping DDL out while allowing concurrent DML writers to operate under row-level locks.
     * @param others tables the statement reads besides
     */
    private void acquireDmlSharedTableLocks(Transaction tx, String tableName, boolean isUpdate, boolean isDelete, Set<String> others) {
        db.ensureDmlWriter(tx);
        Set<String> lockOrder = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        lockOrder.addAll(others);
        lockOrder.add(tableName);
        if (db.getCatalog().hasTable(tableName)) {
            Collection<TableMetadata> tables = db.getCatalog().getAllTables();
            Set<String> seen = new HashSet<>();
            Deque<ActionReach> work = new ArrayDeque<>();
            if (isUpdate) {
                work.add(new ActionReach(db.getCatalog().getTable(tableName), false));
            }
            if (isDelete) {
                work.add(new ActionReach(db.getCatalog().getTable(tableName), true));
            }
            while (!work.isEmpty()) {
                ActionReach reach = work.poll();
                if (!seen.add((reach.isDelete() ? "d:" : "u:") + reach.table().getTableName().toLowerCase())) {
                    continue;
                }
                for (TableMetadata child : tables) {
                    for (ForeignKeyDefinition fk : child.getForeignKeys()) {
                        ForeignKeyDefinition.Action action = reach.isDelete() ? fk.getOnDelete() : fk.getOnUpdate();
                        if (action.modifiesChildren() && fk.getReferencedTable().equalsIgnoreCase(reach.table().getTableName())) {
                            lockOrder.add(child.getTableName());
                            work.add(new ActionReach(child, reach.isDelete() && action == ForeignKeyDefinition.Action.CASCADE));
                        }
                    }
                }
            }
        }
        for (String table : lockOrder) {
            db.acquireStatementReadLock(tx, table);
        }
    }

    private QueryResult executeUpdate(Statement.UpdateStmt stmt, Transaction tx, List<Value> params) {
        acquireDmlSharedTableLocks(tx, stmt.tableName(), true, false, Set.of());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        List<ColumnDefinition> cols = meta.getColumns();
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta, stmt.alias(), stmt.hasRowId());
        List<BoundSet> sets = bindSets(stmt.assignments(), meta, new ColumnBinder(layout, evaluator));

        // each row is checked for a duplicate key as it is written, so the order of rows decides about id = id + 1
        boolean isUniqueKeySet = db.collectEffectiveIndexes(meta).stream().filter(IndexDefinition::isUnique)
                .flatMap(def -> def.getColumns().stream())
                .anyMatch(col -> stmt.assignments().stream().anyMatch(sc -> sc.columnName().equalsIgnoreCase(col)));
        // Phase 1: evaluate WHERE against the pre-statement snapshot, acquire row locks (following RC update chains / RR conflict check),
        // and evaluate all SET expressions before any mutation is applied
        List<PendingChange> planned = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        RowIdMatches rows = findByRowId(meta, tx, layout, stmt.where(), params);
        forEachMatchToLock(meta, tx, layout, rows.rest(), rows.places(), evaluator, isUniqueKeySet, (rid, row) -> {
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                return true;
            }
            boolean isMoved = !locked.rid().equals(rid);
            RowContext evalCtx = isMoved ? new RowContext(layout, valuesOf(locked, rid, meta, layout)) : row;
            if (isMoved && !evaluator.evalBoolean(stmt.where(), evalCtx)) {
                return true;
            }
            Value[] currentValues = evalCtx.getValues();
            planned.add(new PendingChange(locked, currentValues,
                    assign(sets, cols, Arrays.copyOf(currentValues, cols.size()), evalCtx, evaluator)));
            return true;
        });

        // Phase 2: apply all validated updates and referential actions
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        RowChecks checks = new RowChecks(meta, meta.getChecks(), evaluator);
        for (PendingChange change : planned) {
            tx.getLimit().check();
            applyUpdate(meta, change, checks, refs, tx);
        }
        refs.run();

        return QueryResult.ofUpdate(planned.size());
    }

    private static List<BoundSet> bindSets(List<Statement.SetClause> assignments, TableMetadata meta, ColumnBinder binder) {
        return assignments.stream()
                .map(sc -> new BoundSet(sc.columnName(), meta.getColumnIndex(sc.columnName()), binder.bind(sc.value()))).toList();
    }

    /**
     * Evaluates SET for one row.
     * @param values of the row, which are changed and returned; context keeps the old ones
     */
    private Value[] assign(List<BoundSet> sets, List<ColumnDefinition> cols, Value[] values, RowContext context, ExprEvaluator evaluator) {
        for (BoundSet set : sets) {
            if (set.slot() < 0) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + set.columnName());
            }
            ColumnDefinition col = cols.get(set.slot());
            Value v = set.value() instanceof Expr.DefaultExpr
                    ? resolveDefaultValue(col)
                    : ColumnAssignment.assign(evaluator.eval(set.value(), context), col);
            if (!col.isNullable() && v.isNull()) {
                throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column \"" + col.getName() + "\"");
            }
            values[set.slot()] = v;
        }
        return values;
    }

    private void applyUpdate(TableMetadata meta, PendingChange change, RowChecks checks, ReferentialWork refs, Transaction tx) {
        SeonDatabase.LockedRow locked = change.locked();
        checks.validate(change.newValues());
        validateForeignKeys(db.foreignKeys().outgoing(meta), FkScope.OTHER_TABLES, change.newValues(), change.oldValues(), tx);
        RecordId newRid = db.updateRow(tx, meta, locked.rid(), locked.rowBytes(), change.newValues());
        refs.checkAtEnd(meta, locked.rid(), newRid, change.oldValues(), change.newValues(), false);
        refs.updated(meta, change.oldValues(), change.newValues(), newRid);
    }

    private void applyDelete(TableMetadata meta, PendingChange change, ReferentialWork refs, Transaction tx) {
        db.deleteRow(tx, meta, change.locked().rid(), change.locked().rowBytes());
        refs.deleted(meta, change.oldValues(), change.locked().rid());
    }

    /** @return the current values of a row that was read at rid, which stays its _rowid_ if layout has one */
    private static Value[] valuesOf(SeonDatabase.LockedRow locked, RecordId rid, TableMetadata meta, RowContext.SchemaLayout layout) {
        Value[] values = RowCodec.decode(locked.rowBytes(), meta.getColumns());
        return layout.endsWithRowId() ? concat(values, new Value[]{Value.ofBigInt(rid.asLong())}) : values;
    }

    /**
     * Runs the subquery of EXISTS (SELECT .. WHERE t._rowid_ = x._rowid_ AND ..) once instead of once for each row of t.
     * @param layout of t, the target of an UPDATE or DELETE
     * @return no places when where has no such condition or that reads more of t
     */
    private RowIdMatches findByRowId(TableMetadata meta, Transaction tx, RowContext.SchemaLayout layout, Expr where, List<Value> params) {
        RowIdMatches unknown = new RowIdMatches(null, where);
        if (where == null || !layout.endsWithRowId() || needsWriter(where) || ExprEvaluator.containsNextValue(where)) {
            return unknown;
        }
        List<Expr> conjuncts = new ArrayList<>();
        IndexPlanner.flattenAnd(where, conjuncts);
        for (Expr conjunct : conjuncts) {
            if (!(conjunct instanceof Expr.ExistsSubquery exists) || exists.negated() || exists.subquery().where() == null
                    || exists.subquery().from() == null || exists.subquery().hasDerivedTable() || hasAggregate(exists.subquery())
                    || exists.subquery().limit() != null || exists.subquery().offset() != null) {
                continue;
            }
            Statement.SelectStmt sub = exists.subquery();
            if (db.tempTables.find(sub.from().tableName()) != null
                    || sub.joins().stream().anyMatch(join -> db.tempTables.find(join.table().tableName()) != null)) {
                continue;
            }
            RowContext.SchemaLayout inner = new RowContext.SchemaLayout();
            inner.addTable(db.getCatalog().getTable(sub.from().tableName()), sub.from().alias(), true);
            for (Statement.JoinClause join : sub.joins()) {
                inner.addTable(db.getCatalog().getTable(join.table().tableName()), join.table().alias(), true);
            }
            Expr.ColumnRef found = null;
            Expr rest = null;
            List<Expr> parts = new ArrayList<>();
            IndexPlanner.flattenAnd(sub.where(), parts);
            for (Expr part : parts) {
                Expr.ColumnRef own = null;
                if (found == null && part instanceof Expr.Binary b && "=".equals(b.op())
                        && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r) {
                    own = inner.isRowId(inner.tryResolve(l.qualifier(), l.columnName())) ? l : r;
                    Expr.ColumnRef other = own == l ? r : l;
                    boolean isPair = inner.isRowId(inner.tryResolve(own.qualifier(), own.columnName()))
                            && inner.tryResolve(other.qualifier(), other.columnName()) < 0
                            && layout.isRowId(layout.tryResolve(other.qualifier(), other.columnName()));
                    own = isPair ? own : null;
                }
                found = own == null ? found : own;
                rest = own == null ? and(rest, part) : rest;
            }
            if (found == null) {
                continue;
            }
            Statement.SelectStmt once = new Statement.SelectStmt(false, List.of(new Statement.SelectItem(found, null, false, null)),
                    sub.from(), sub.joins(), rest, List.of(), null, List.of(), null, null, false, Statement.LockWait.DEFAULT);
            try {
                List<Value> numbers = executeSelect(once, tx, params).getRows().stream().map(row -> row[0]).toList();
                Expr others = conjuncts.stream().filter(other -> other != conjunct).reduce(null, QueryExecutor::and);
                return new RowIdMatches(IndexPlanner.placesOf(numbers, meta), others);
            } catch (SeonSqlException e) {
                String state = e.getSqlState().getCode();
                if (!state.startsWith("42") && !state.startsWith("22")) {
                    throw e;
                }
                // it reads another column of t, or fails for a row that belongs to none of t
            }
        }
        return unknown;
    }

    private QueryResult executeDelete(Statement.DeleteStmt stmt, Transaction tx, List<Value> params) {
        acquireDmlSharedTableLocks(tx, stmt.tableName(), false, true, Set.of());
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta, stmt.alias(), stmt.hasRowId());

        // Phase 1: evaluate WHERE against the pre-statement snapshot and acquire row locks
        List<PendingChange> matched = new ArrayList<>();
        Set<RecordId> lockedTips = new HashSet<>();
        RowIdMatches rows = findByRowId(meta, tx, layout, stmt.where(), params);
        forEachMatchToLock(meta, tx, layout, rows.rest(), rows.places(), evaluator, false, (rid, row) -> {
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid);
            if (locked == null || !lockedTips.add(locked.rid())) {
                return true;
            }
            boolean isMoved = !locked.rid().equals(rid);
            RowContext current = isMoved ? new RowContext(layout, valuesOf(locked, rid, meta, layout)) : row;
            if (!isMoved || evaluator.evalBoolean(stmt.where(), current)) {
                matched.add(new PendingChange(locked, current.getValues(), null));
            }
            return true;
        });

        // Phase 2: apply deletions and referential actions
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        for (PendingChange change : matched) {
            tx.getLimit().check();
            applyDelete(meta, change, refs, tx);
        }
        refs.run();

        return QueryResult.ofUpdate(matched.size());
    }

    private QueryResult executeMerge(Statement.MergeStmt stmt, Transaction tx, List<Value> params) {
        db.tempTables.refuse(stmt.tableName());
        Statement.TableRef source = stmt.source();
        List<Statement.SelectItem> items = new ArrayList<>();
        items.add(new Statement.SelectItem(null, null, true, null));
        Statement.SelectStmt read = new Statement.SelectStmt(false, items, source, List.of(), null, List.of(), null, List.of(),
                null, null, false, Statement.LockWait.DEFAULT);
        Set<String> sourceTables = new HashSet<>();
        DerivedSelect.addTables(read, sourceTables, db);
        acquireDmlSharedTableLocks(tx, stmt.tableName(), stmt.has(Statement.MergeAction.Kind.UPDATE),
                stmt.has(Statement.MergeAction.Kind.DELETE), sourceTables);
        TableMetadata meta = db.getCatalog().getTable(stmt.tableName());
        List<ColumnDefinition> cols = meta.getColumns();
        String sourceName = source.alias() == null ? source.tableName() : source.alias();
        if (sourceName.equalsIgnoreCase(stmt.alias() == null ? stmt.tableName() : stmt.alias())) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "MERGE has the name " + sourceName + " for its target and its source");
        }
        if (source.hasRowId() && source.source() == null
                && db.getCatalog().getTable(source.tableName()).getColumnIndex(RowContext.SchemaLayout.ROW_ID) < 0) {
            items.add(new Statement.SelectItem(new Expr.ColumnRef(null, RowContext.SchemaLayout.ROW_ID), null, false, null));
        }

        // a pair is a source row, its number, and a target row with its _rowid_ or NULL for none
        QueryResult found = executeSelect(read, tx, params);
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        for (QueryResult.ResultColumn column : found.getColumns()) {
            layout.addDerivedColumn(sourceName, column.label(), column.type() == null ? DataType.VARCHAR : column.type(), column.nullable());
        }
        int numberSlot = layout.size();
        layout.addDerivedColumn(null, "", DataType.BIGINT, false);
        int targetSlot = layout.size();
        layout.addTable(meta, stmt.alias(), true);
        int rowIdSlot = layout.size() - 1;
        if (!layout.endsWithRowId()) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "MERGE into a table that has a column _rowid_ is not supported");
        }
        List<Value[]> sourceRows = new ArrayList<>(found.getRows().size());
        for (Value[] row : found.getRows()) {
            Value[] numbered = Arrays.copyOf(row, targetSlot);
            numbered[numberSlot] = Value.ofBigInt(sourceRows.size());
            sourceRows.add(numbered);
        }

        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params);
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        List<BoundAction> actions = new ArrayList<>();
        for (Statement.MergeAction action : stmt.actions()) {
            boolean isInsert = action.kind() == Statement.MergeAction.Kind.INSERT;
            BoundAction bound = new BoundAction(action.kind(), binder.bind(action.condition()), bindSets(action.sets(), meta, binder),
                    isInsert ? insertTargets(meta, action.columns()) : null, action.values().stream().map(binder::bind).toList());
            if (isInsert && bound.values().size() != bound.targets().length) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match value count");
            }
            for (BoundSet set : bound.sets()) {
                if (set.slot() < 0) {
                    throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + set.columnName());
                }
            }
            actions.add(bound);
        }
        JoinOutput pairs = new JoinOutput(layout, stmt.on(), null, evaluator, tx.getLimit(), 0, false);
        MatchReader target = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, null, evaluator, null);
        executeJoin(pairs, sourceRows, meta, target, targetSlot, Statement.JoinType.LEFT, tx, read,
                !ExprEvaluator.containsNextValue(stmt.on()), null);

        // Phase 1: lock the target rows and evaluate every value before anything changes
        RowInserter inserter = new RowInserter(meta, tx, evaluator);
        List<PendingChange> planned = new ArrayList<>();
        Map<RecordId, Boolean> isDeletedByTip = new HashMap<>();
        Expr on = binder.bind(stmt.on());
        int next = 0;
        while (next < pairs.rows.size()) {
            Value[] pair;
            boolean isMatched = false;
            do {
                tx.getLimit().check();
                pair = pairs.rows.get(next++);
                if (pair[rowIdSlot].isNull()) {
                    continue;
                }
                RecordId rid = RecordId.ofLong(pair[rowIdSlot].asLong());
                SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid);
                if (locked == null || isDeletedByTip.getOrDefault(locked.rid(), false)) {
                    continue;
                }
                RowContext context = new RowContext(layout, pair);
                if (!locked.rid().equals(rid)) {
                    System.arraycopy(RowCodec.decode(locked.rowBytes(), cols), 0, pair, targetSlot, cols.size());
                    if (!evaluator.evalBoolean(on, context)) {
                        continue;
                    }
                }
                if (isDeletedByTip.containsKey(locked.rid())) {
                    throw new SeonSqlException(SqlState.CARDINALITY_VIOLATION,
                            "MERGE matches a row of " + meta.getTableName() + " with more than one source row");
                }
                isMatched = true;
                BoundAction action = findAction(actions, true, context, evaluator);
                isDeletedByTip.put(locked.rid(), action != null && action.kind() == Statement.MergeAction.Kind.DELETE);
                if (action != null) {
                    Value[] oldValues = Arrays.copyOfRange(pair, targetSlot, rowIdSlot);
                    planned.add(new PendingChange(locked, oldValues, action.kind() == Statement.MergeAction.Kind.DELETE ? null
                            : assign(action.sets(), cols, oldValues.clone(), context, evaluator)));
                }
            } while (next < pairs.rows.size() && pairs.rows.get(next)[numberSlot].equals(pair[numberSlot]));
            if (!isMatched) {
                Arrays.fill(pair, targetSlot, pair.length, Value.NULL);
                RowContext context = new RowContext(layout, pair);
                BoundAction action = findAction(actions, false, context, evaluator);
                if (action != null) {
                    planned.add(new PendingChange(null, null, inserter.rowOf(action.targets(), action.values(), context)));
                }
            }
        }

        // Phase 2: apply the changes in the order of the source rows
        ReferentialWork refs = new ReferentialWork(tx, evaluator);
        RowChecks checks = new RowChecks(meta, meta.getChecks(), evaluator);
        for (PendingChange change : planned) {
            tx.getLimit().check();
            if (change.locked() == null) {
                RecordId rid = inserter.insert(change.newValues(), false);
                refs.checkAtEnd(meta, null, rid, null, change.newValues(), false);
            } else if (change.newValues() == null) {
                applyDelete(meta, change, refs, tx);
            } else {
                applyUpdate(meta, change, checks, refs, tx);
            }
        }
        refs.run();
        return QueryResult.ofUpdate(planned.size(), inserter.generatedKeys);
    }

    /** @return the first WHEN that applies to a pair, or null */
    private static BoundAction findAction(List<BoundAction> actions, boolean isMatched, RowContext pair, ExprEvaluator evaluator) {
        for (BoundAction action : actions) {
            if (isMatched != (action.kind() == Statement.MergeAction.Kind.INSERT) && evaluator.evalBoolean(action.condition(), pair)) {
                return action;
            }
        }
        return null;
    }

    private record RowChange(TableMetadata table, Value[] oldRow, Value[] newRow) {
    }

    /** @param key a key the parent lost; isStrict = RESTRICT, which fails even when the parent key exists again */
    private record PendingCheck(IncomingKey in, IndexKey key, boolean isDelete, boolean isStrict) {
    }

    /** @param isByAction true when also the keys to other tables wait for the end of the statement */
    private record RowCheck(RowChange change, boolean isByAction) {
    }

    /**
     * Referential actions of one DML statement: actions run in rounds after the target rows change,
     * RESTRICT / NO ACTION references are verified against the end-of-statement state.
     */
    private final class ReferentialWork {
        private final Transaction tx;
        private final ExprEvaluator evaluator;
        private final ForeignKeys foreignKeys = db.foreignKeys();
        private final Map<String, RowChecks> rowChecks = new HashMap<>();
        // cells rewritten in this statement are not rewritten again, which ends ON UPDATE key cycles
        private final Map<String, Map<RecordId, Set<Integer>>> rewritten = new HashMap<>();
        private final List<PendingCheck> checks = new ArrayList<>();
        // a key a row got from this statement may point at a row the statement changes later, as in INSERT
        private final Map<String, Map<RecordId, RowCheck>> endChecks = new HashMap<>();
        private List<RowChange> pending = new ArrayList<>();

        ReferentialWork(Transaction tx, ExprEvaluator evaluator) {
            this.tx = tx;
            this.evaluator = evaluator;
        }

        void deleted(TableMetadata meta, Value[] oldRow, RecordId rid) {
            if (!foreignKeys.incoming(meta).isEmpty()) {
                pending.add(new RowChange(meta, oldRow, null));
            }
            Map<RecordId, Set<Integer>> cells = rewritten.get(meta.getTableName().toLowerCase());
            if (cells != null) {
                cells.remove(rid);
            }
            Map<RecordId, RowCheck> tableChecks = endChecks.get(meta.getTableName().toLowerCase());
            if (tableChecks != null) {
                tableChecks.remove(rid);
            }
        }

        /** @param isByAction false when the keys to other tables were checked already, so only those to itself are left */
        void checkAtEnd(TableMetadata meta, RecordId oldRid, RecordId newRid, Value[] oldRow, Value[] newRow, boolean isByAction) {
            List<OutgoingKey> keys = foreignKeys.outgoing(meta);
            if (keys.isEmpty()) {
                return;
            }
            String table = meta.getTableName().toLowerCase();
            Map<RecordId, RowCheck> tableChecks = endChecks.get(table);
            RowCheck earlier = tableChecks == null ? null : tableChecks.remove(oldRid);
            boolean isNeeded = earlier != null;
            for (int i = 0; i < keys.size() && !isNeeded; i++) {
                OutgoingKey key = keys.get(i);
                isNeeded = (isByAction || key.scope() == FkScope.SELF) && isKeyOnlyIn(newRow, oldRow, key.columns());
            }
            if (isNeeded) {
                Value[] firstRow = earlier == null ? oldRow : earlier.change().oldRow();
                endChecks.computeIfAbsent(table, k -> new LinkedHashMap<>()).put(newRid, new RowCheck(
                        new RowChange(meta, firstRow, newRow), isByAction || (earlier != null && earlier.isByAction())));
            }
        }

        void updated(TableMetadata meta, Value[] oldRow, Value[] newRow, RecordId newRid) {
            if (foreignKeys.incoming(meta).isEmpty()) {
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
                    for (IncomingKey in : foreignKeys.incoming(changes.get(0).table())) {
                        apply(in, changes);
                    }
                }
            }
            for (Map<RecordId, RowCheck> tableChecks : endChecks.values()) {
                for (RowCheck check : tableChecks.values()) {
                    RowChange c = check.change();
                    validateForeignKeys(foreignKeys.outgoing(c.table()), FkScope.SELF, c.newRow(), c.oldRow(), tx);
                    if (check.isByAction()) {
                        validateForeignKeys(foreignKeys.outgoing(c.table()), FkScope.OTHER_TABLES, c.newRow(), c.oldRow(), tx);
                    }
                }
            }
            Map<IncomingKey, Predicate<IndexKey>> lookups = new HashMap<>();
            for (PendingCheck pc : checks) {
                tx.getLimit().check();
                IncomingKey in = pc.in();
                if (!lookups.computeIfAbsent(in, this::childKeyLookup).test(pc.key())) {
                    continue;
                }
                if (!pc.isStrict() && existsKey(in.parent(), in.parent().keyFrom(pc.key()), tx, false)) {
                    continue;
                }
                String child = in.child().table().getTableName();
                throw new SeonSqlException(SqlState.FOREIGN_KEY_VIOLATION, "Foreign key constraint violation: \"" + in.fk().nameIn(child)
                        + ": cannot " + (pc.isDelete() ? "delete" : "change") + " key " + pc.key() + " of "
                        + in.parent().table().getTableName() + ", referenced by " + child + "\"");
            }
        }

        /** @return membership test for the child key; an unindexed child is scanned once per statement */
        private Predicate<IndexKey> childKeyLookup(IncomingKey in) {
            KeyLookup child = in.child();
            db.acquireStatementReadLock(tx, child.table().getTableName());
            if (child.index() != null) {
                return key -> existsKey(child, key, tx, false);
            }
            Set<IndexKey> wanted = new HashSet<>();
            for (PendingCheck pc : checks) {
                if (pc.in() == in) {
                    wanted.add(pc.key());
                }
            }
            Snapshot freshSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
            try {
                return findKeys(child, wanted, freshSnap, tx)::contains;
            } finally {
                db.getTransactionManager().releaseSnapshot(freshSnap);
            }
        }

        private void apply(IncomingKey in, List<RowChange> changes) {
            int[] parentColumns = in.parent().columns();
            Set<IndexKey> sharedKeys = Set.of();
            if (!in.isParentUnique()) {
                Set<IndexKey> oldKeys = new HashSet<>();
                changes.forEach(c -> oldKeys.add(in.parent().keyFrom(c.oldRow(), parentColumns)));
                oldKeys.remove(null);
                sharedKeys = findKeys(in.parent(), oldKeys, tx.activeSnapshot(), tx);
            }
            Map<IndexKey, RowChange> lostKeys = new HashMap<>();
            for (RowChange c : changes) {
                if (!isKeyOnlyIn(c.oldRow(), c.newRow(), parentColumns)) {
                    continue;
                }
                boolean isDelete = c.newRow() == null;
                IndexKey key = in.child().keyFrom(c.oldRow(), parentColumns);
                // a text that no BINARY equals has no children, and one that only changed its case keeps them
                if (key == null || in.parent().isTextOfBytes() && !isDelete
                        && key.equals(in.child().keyFrom(c.newRow(), parentColumns))) {
                    continue;
                }
                ForeignKeyDefinition.Action action = isDelete ? in.fk().getOnDelete() : in.fk().getOnUpdate();
                if (!in.isParentUnique() && sharedKeys.contains(in.parent().keyFrom(c.oldRow(), parentColumns))) {
                    // another parent row still carries the key, so its children keep a valid reference
                    checks.add(new PendingCheck(in, key, isDelete, false));
                } else if (!action.modifiesChildren()) {
                    checks.add(new PendingCheck(in, key, isDelete, action == ForeignKeyDefinition.Action.RESTRICT));
                } else if (isDelete) {
                    lostKeys.put(key, c);
                } else {
                    lostKeys.putIfAbsent(key, c);
                }
            }
            if (lostKeys.isEmpty()) {
                return;
            }
            TableMetadata child = in.child().table();
            db.acquireStatementReadLock(tx, child.getTableName());
            List<RecordId> childRids = new ArrayList<>();
            Snapshot freshChildSnap = db.getTransactionManager().takeSnapshot(tx.getTxId());
            try {
                forEachRowWithKey(in.child(), lostKeys.keySet(), freshChildSnap, tx, (key, rid) -> childRids.add(rid));
            } finally {
                db.getTransactionManager().releaseSnapshot(freshChildSnap);
            }
            // every statement locks in the same order, no matter which index it read
            Collections.sort(childRids);
            for (RecordId rid : childRids) {
                tx.getLimit().check();
                applyToChild(in, lostKeys, rid);
            }
        }

        private void applyToChild(IncomingKey in, Map<IndexKey, RowChange> lostKeys, RecordId rid) {
            TableMetadata child = in.child().table();
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, child, rid);
            if (locked == null) {
                return;
            }
            List<ColumnDefinition> cols = child.getColumns();
            int[] fkColumns = in.child().columns();
            Value[] row = RowCodec.decode(locked.rowBytes(), cols);
            IndexKey key = in.child().keyFrom(row, fkColumns);
            RowChange lost = lostKeys.get(key);
            if (lost == null) {
                return;
            }
            boolean isDelete = lost.newRow() == null;
            ForeignKeyDefinition.Action action = isDelete ? in.fk().getOnDelete() : in.fk().getOnUpdate();
            if (isDelete && action == ForeignKeyDefinition.Action.CASCADE) {
                db.deleteRow(tx, child, locked.rid(), locked.rowBytes());
                deleted(child, row, locked.rid());
                return;
            }
            Map<RecordId, Set<Integer>> childCells = rewritten.computeIfAbsent(child.getTableName().toLowerCase(), k -> new HashMap<>());
            Set<Integer> cells = childCells.getOrDefault(locked.rid(), new HashSet<>());
            Value[] newRow = Arrays.copyOf(row, row.length);
            boolean isRewritten = false;
            for (int i = 0; i < fkColumns.length; i++) {
                int column = fkColumns[i];
                ColumnDefinition col = cols.get(column);
                newRow[column] = switch (action) {
                    case CASCADE -> {
                        Value v = lost.newRow()[in.parent().columns()[i]];
                        yield ColumnAssignment.assign(col.getType() == DataType.BINARY ? v.textAsBytes() : v, col);
                    }
                    case SET_NULL -> Value.ofNull(col.getType());
                    default -> resolveDefaultValue(col);
                };
                boolean isChanged = newRow[column].isNull() || newRow[column].compareTo(row[column]) != 0;
                isRewritten |= isChanged && cells.contains(column);
            }
            if (isRewritten || !isKeyOnlyIn(row, newRow, fkColumns)) {
                // rewritten before, or SET DEFAULT kept the key: it must then resolve at statement end
                checks.add(new PendingCheck(in, key, isDelete, false));
                return;
            }
            for (int column : fkColumns) {
                if (newRow[column].isNull() && !cols.get(column).isNullable()) {
                    throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column \"" + cols.get(column).getName()
                            + "\" (ON " + (isDelete ? "DELETE " : "UPDATE ") + action.name().replace('_', ' ') + ")");
                }
            }
            rowChecks.computeIfAbsent(child.getTableName().toLowerCase(), k -> new RowChecks(child, child.getChecks(), evaluator))
                    .validate(newRow);
            RecordId newRid = db.updateRow(tx, child, locked.rid(), locked.rowBytes(), newRow);
            checkAtEnd(child, locked.rid(), newRid, row, newRow, true);
            for (int column : fkColumns) {
                if (newRow[column].isNull() || newRow[column].compareTo(row[column]) != 0) {
                    cells.add(column);
                }
            }
            childCells.remove(locked.rid());
            childCells.put(newRid, cells);
            if (!foreignKeys.incoming(child).isEmpty()) {
                pending.add(new RowChange(child, row, newRow));
            }
        }
    }

    public QueryResult executeSelect(Statement.SelectStmt stmt, Transaction tx, List<Value> params) {
        return executeSelect(stmt, tx, params, null, new ExprEvaluator.StatementCache(), Wanted.ALL);
    }

    /**
     * @param boundary RowContext.boundary of the enclosing row for a subquery, null for a top-level SELECT;
     *                 every row context built here chains to it so outer columns resolve after local ones
     */
    QueryResult executeSelect(
            Statement.SelectStmt stmt,
            Transaction tx,
            List<Value> params,
            RowContext boundary,
            ExprEvaluator.StatementCache subqueryCache,
            Wanted wanted
    ) {
        if (tx != null && !tx.isWriter() && needsWriter(stmt)) {
            db.ensureDmlWriter(tx);
        }
        ExprEvaluator evaluator = new ExprEvaluator(this, tx, params, boundary, subqueryCache);
        evaluator.setHeapOrdered(wanted == Wanted.ALL_IN_HEAP_ORDER);
        if (stmt.hasWindow()) {
            return new WindowSelect(stmt, evaluator).execute(tx, wanted == Wanted.ANY_ROW);
        }

        if (stmt.from() == null) {
            RowContext.SchemaLayout noColumns = new RowContext.SchemaLayout();
            boolean isMatch = evaluator.evalBoolean(stmt.where(), null);
            boolean isPlain = isMatch && stmt.groupBy().isEmpty() && stmt.having() == null && stmt.orderBy().isEmpty()
                    && stmt.limit() == null && stmt.offset() == null;
            for (int i = 0; isPlain && i < stmt.items().size(); i++) {
                isPlain = !ExprEvaluator.containsAggregate(stmt.items().get(i).expr());
            }
            if (!isPlain) {
                List<RowContext> filtered = isMatch ? List.of(new RowContext(noColumns, new Value[0], boundary)) : List.of();
                return finishSelect(stmt, noColumns, filtered, hasAggregate(stmt), null, evaluator, tx);
            }
            List<QueryResult.ResultColumn> resultCols = new ArrayList<>();
            Value[] row = new Value[stmt.items().size()];
            for (int i = 0; i < stmt.items().size(); i++) {
                Statement.SelectItem item = stmt.items().get(i);
                Value v = evaluator.eval(item.expr(), null);
                row[i] = v;
                String label = item.alias() != null ? item.alias() : inferLabel(item.expr(), i);
                DataType dt = v.getType() != null ? v.getType() : inferExprType(item.expr(), noColumns);
                resultCols.add(new QueryResult.ResultColumn("", label, label, dt, true));
            }
            return QueryResult.ofResultSet(resultCols, Collections.singletonList(row));
        }
        if (stmt.hasDerivedTable()) {
            return new DerivedSelect(stmt, this, tx, evaluator).execute(wanted == Wanted.ANY_ROW);
        }

        if (stmt.from() != null && !db.getCatalog().hasTable(stmt.from().tableName())) {
            if ("sequences".equalsIgnoreCase(stmt.from().tableName())) {
                return executeVirtualSequencesQuery();
            }
            // a temporary table, or none at all, which this reports
            return new DerivedSelect(stmt, this, tx, evaluator).execute(wanted == Wanted.ANY_ROW);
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
        layout.addTable(baseMeta, stmt.from().alias(), stmt.from().hasRowId());
        // names resolve against all tables: a later table may own a qualifier that is used twice
        RowContext.SchemaLayout joined = layout;
        int[] ends = new int[stmt.joins().size() + 1];
        if (!stmt.joins().isEmpty()) {
            joined = new RowContext.SchemaLayout();
            joined.addTable(baseMeta, stmt.from().alias(), stmt.from().hasRowId());
            for (int i = 0; i < stmt.joins().size(); i++) {
                Statement.TableRef right = stmt.joins().get(i).table();
                TableMetadata meta = db.getCatalog().findTable(right.tableName());
                if (meta == null) {
                    return new DerivedSelect(stmt, this, tx, evaluator).execute(wanted == Wanted.ANY_ROW);
                }
                ends[i] = joined.size();
                joined.addTable(meta, right.alias(), right.hasRowId());
            }
            ends[stmt.joins().size()] = joined.size();
        }
        // without a join WHERE is done with once a row is read
        BitSet columns = ColumnBinder.columnsRead(stmt.joins().isEmpty() ? stmt.withoutWhere() : stmt, joined);

        boolean hasAggregate = hasAggregate(stmt);
        if (stmt.lockWait().isSkipLocked() && (!stmt.joins().isEmpty() || hasAggregate || stmt.distinct())) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "SKIP LOCKED is not supported with a join, an aggregate, GROUP BY, HAVING or DISTINCT");
        }
        // DISTINCT and ORDER BY never empty a non-empty result; aggregates, LIMIT and OFFSET can
        boolean isFirstMatchEnough = wanted == Wanted.ANY_ROW && !hasAggregate && stmt.limit() == null && stmt.offset() == null;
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
                TempTables.Budget budget = evaluator.budget(layout, columns);
                forEachMatch(baseMeta, tx, layout, stmt.where(), evaluator, columns, false,
                        match -> {
                            RowContext row = match.row();
                            if (budget != null) {
                                budget.add(row.getValues());
                            }
                            return located.add(new LocatedRow(match.rid(), row));
                        });
                located.sort((a, b) -> order.compare(a.row().getValues(), a.rid(), b.row().getValues(), b.rid()));
                located.forEach(lr -> matches.add(lr.row()));
            } else if (stmt.forUpdate()) {
                Set<RecordId> lockedTips = new HashSet<>();
                forEachMatchToLock(baseMeta, tx, layout, stmt.where(), null, evaluator, false, (rid, row) -> {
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
                TempTables.Budget budget = evaluator.budget(layout, columns);
                Consumer<RowContext> target = early != null ? early::add : budget == null ? matches::add : row -> {
                    budget.add(row.getValues());
                    matches.add(row);
                };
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
            boolean isIndexUsable = isIndexUsable(stmt);
            Expr[] whereByStep = isIndexUsable ? splitWhereByJoin(stmt.where(), joined, ends, evaluator) : null;
            ImpliedConditions implied = isIndexUsable ? new ImpliedConditions(stmt, whereByStep, joined, ends, evaluator) : null;
            List<Value[]> baseRows = new ArrayList<>();
            List<RecordId> ridsToLock = new ArrayList<>();
            forEachMatch(baseMeta, tx, layout, isIndexUsable ? whereByStep[0] : null, null,
                    isIndexUsable ? () -> implied.on(0) : null, evaluator, columns, false,
                    match -> stmt.forUpdate() ? ridsToLock.add(match.rid()) : baseRows.add(match.values()));
            List<Value[]> workingRows = stmt.forUpdate() ? lockRows(tx, baseMeta, layout, ridsToLock, stmt.lockWait()) : baseRows;
            long heldBytes = 0;
            for (int i = 0; i < stmt.joins().size(); i++) {
                Statement.JoinClause jc = stmt.joins().get(i);
                TableMetadata rightMeta = db.getCatalog().getTable(jc.table().tableName());
                int leftWidth = layout.size();
                layout.addTable(rightMeta, jc.table().alias(), jc.table().hasRowId());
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
                int rightTable = i + 1;
                // more left rows, or a later join, would multiply the right rows that are read in vain
                boolean isOnePass = isLast && workingRows.size() == 1;
                executeJoin(output, workingRows, rightMeta, rightRows, leftWidth, jc.joinType(), tx, stmt, isIndexUsable,
                        isIndexUsable ? () -> isOnePass && indexPlanner.isTiny(rightMeta) ? null : implied.on(rightTable) : null);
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

        return finishSelect(stmt, layout, filtered, hasAggregate, aggregation, evaluator, tx);
    }

    static boolean hasAggregate(Statement.SelectStmt stmt) {
        return !stmt.groupBy().isEmpty()
                || stmt.having() != null
                || stmt.items().stream().anyMatch(it -> !it.allColumns() && ExprEvaluator.containsAggregate(it.expr()));
    }

    /**
     * Does everything that comes after WHERE.
     * @param filtered the rows WHERE holds for
     * @param aggregation has these rows already; null when they are still to be added or there is no aggregate
     */
    QueryResult finishSelect(
            Statement.SelectStmt stmt,
            RowContext.SchemaLayout layout,
            List<RowContext> filtered,
            boolean hasAggregate,
            Aggregation aggregation,
            ExprEvaluator evaluator,
            Transaction tx
    ) {
        List<Statement.SelectItem> expandedItems = expandSelectItems(stmt.items(), layout);
        List<QueryResult.ResultColumn> resultColumns = buildResultColumns(expandedItems, layout, evaluator.scope());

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
        return finishProjected(stmt, resultColumns, projected, sortExprs, evaluator, tx);
    }

    /**
     * Does ORDER BY, DISTINCT, OFFSET and LIMIT.
     * @param sortExprs the expressions of ORDER BY, bound
     */
    QueryResult finishProjected(
            Statement.SelectStmt stmt,
            List<QueryResult.ResultColumn> resultColumns,
            List<ProjectedRow> projected,
            List<Expr> sortExprs,
            ExprEvaluator evaluator,
            Transaction tx
    ) {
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

    static List<ProjectedRow> project(
            List<Statement.SelectItem> items,
            RowContext.SchemaLayout layout,
            List<RowContext> rows,
            ExprEvaluator evaluator,
            Transaction tx
    ) {
        List<ProjectedRow> projected = new ArrayList<>(rows.size());
        Expr[] exprs = bindItems(items, layout, evaluator);
        TempTables.Budget budget = evaluator.budget(exprs.length);
        for (RowContext ctx : rows) {
            tx.getLimit().checkAt(projected.size());
            Value[] out = new Value[exprs.length];
            for (int i = 0; i < exprs.length; i++) {
                out[i] = evaluator.eval(exprs[i], ctx);
            }
            if (budget != null) {
                budget.add(out);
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
        RowContext latest = new RowContext(row.getLayout(), valuesOf(locked, rid, meta, row.getLayout()), evaluator.scope());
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
            if (slot < 0 || layout.isRowId(slot)) {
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
        IndexPlanner.IndexScan lookup = sorted != null ? indexPlanner.plan(conditions, false)
                : indexPlanner.planWithSubquery(conditions, false, rowsNeeded);
        MatchReader reader = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, where, evaluator, columns);
        MatchCollector matches = new MatchCollector(reader, tx, rowsNeeded, evaluator.budget(layout, columns));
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
            } else if (node instanceof Expr.FunctionCall fn && fn.isAggregate()) {
                if (fn.star() && "COUNT".equalsIgnoreCase(fn.name())) {
                    isCounting = true;
                    continue;
                }
                boolean isMin = "MIN".equalsIgnoreCase(fn.name());
                int slot = (isMin || "MAX".equalsIgnoreCase(fn.name())) && !fn.distinct() && fn.args().size() == 1
                        && fn.args().get(0) instanceof Expr.ColumnRef ref
                        ? layout.tryResolve(ref.qualifier(), ref.columnName()) : -1;
                // equal DECIMAL or DOUBLE values may look different, and the scan returns the first of them
                if (slot < 0 || layout.isRowId(slot) || layout.getSlots().get(slot).type() == DataType.DECIMAL
                        || layout.getSlots().get(slot).type() == DataType.DOUBLE) {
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
            MatchCollector first = new MatchCollector(reader, tx, 1, null);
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
        /** Null when there is no limit. */
        private final TempTables.Budget budget;
        private final List<RowContext> rows = new ArrayList<>();
        private int rowsRead;

        MatchCollector(MatchReader reader, Transaction tx, int rowsNeeded, TempTables.Budget budget) {
            this.reader = reader;
            this.tx = tx;
            this.rowsNeeded = rowsNeeded;
            this.budget = budget;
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
                RowContext row = reader.row();
                if (budget != null) {
                    budget.add(row.getValues());
                }
                rows.add(row);
            }
        }
    }

    /** @return true when conditions of a join may leave out rows before WHERE sees them joined */
    static boolean isIndexUsable(Statement.SelectStmt stmt) {
        // a RIGHT JOIN returns rows for every unmatched right row, so no earlier row may be missing
        return !stmt.forUpdate() && !ExprEvaluator.containsNextValue(stmt)
                && stmt.joins().stream().noneMatch(jc -> jc.joinType() == Statement.JoinType.RIGHT);
    }

    /**
     * AND conditions of WHERE by the step that can check them first: 0 the first table, i the i-th join.
     * Those that might fail stay together in one more element at the end, for the rows that pass all others.
     * @param joined every table of the statement in FROM order, each up to the slot in ends; elements may be null
     */
    static Expr[] splitWhereByJoin(Expr where, RowContext.SchemaLayout joined, int[] ends, ExprEvaluator evaluator) {
        Expr[] byStep = new Expr[ends.length + 1];
        if (where == null) {
            return byStep;
        }
        List<ErrorFreeCheck> checks = new ArrayList<>();
        for (int end : ends) {
            checks.add(new ErrorFreeCheck(joined, end, evaluator));
        }
        List<Expr> conjuncts = new ArrayList<>();
        IndexPlanner.flattenAnd(where, conjuncts);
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
    static Expr and(Expr a, Expr b) {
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
    static final class JoinOutput {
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
        final List<Value[]> rows = new ArrayList<>();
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
            this.maxBytes = maxBytes();
            this.rowBytes = rowBytes(layout.size());
            this.maxRows = Math.max(0, maxBytes - heldBytes) / rowBytes;
        }

        /** @return memory that the rows a join keeps and those of derived tables may take */
        static long maxBytes() {
            long maxMb = Long.getLong("seonsql.maxJoinMb", 0);
            return maxMb > 0 ? Math.min(maxMb, Long.MAX_VALUE >> 20) << 20 : Runtime.getRuntime().maxMemory() / 2;
        }

        /** @return estimated size of a row of so many columns, without its values */
        static long rowBytes(int width) {
            // references take 8 bytes once the heap is too large for compressed ones
            return JOINED_ROW_BYTES + (Runtime.getRuntime().maxMemory() < 32L << 30 ? 4L : 8L) * width;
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

    /** @param rightCondition gives what holds for every right row that matters, on a layout of the right table alone; null for none */
    void executeJoin(
            JoinOutput output,
            List<Value[]> leftRows,
            TableMetadata rightMeta,
            MatchReader right,
            int leftWidth,
            Statement.JoinType joinType,
            Transaction tx,
            Statement.SelectStmt stmt,
            boolean isIndexUsable,
            Supplier<Expr> rightCondition
    ) {
        if (isIndexUsable && executeIndexJoin(output, leftRows, rightMeta, right, leftWidth, joinType, tx)) {
            return;
        }

        List<Value[]> rightRows = new ArrayList<>();
        List<RecordId> ridsToLock = new ArrayList<>();
        Expr implied = rightCondition == null ? null : rightCondition.get();
        if (implied != null) {
            RowContext.SchemaLayout alone = new RowContext.SchemaLayout();
            alone.addTable(rightMeta, null, output.layout.endsWithRowId());
            forEachMatch(rightMeta, tx, alone, null, null, () -> implied, output.evaluator, right.columns(), false,
                    match -> rightRows.add(match.values()));
            joinRows(output, leftRows, rightRows, leftWidth, output.layout.size() - leftWidth, joinType);
            return;
        }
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
            rightRows.addAll(lockRows(tx, rightMeta, output.layout, ridsToLock, stmt.lockWait()));
        }
        joinRows(output, leftRows, rightRows, leftWidth, output.layout.size() - leftWidth, joinType);
    }

    /** Adds the pairs in the order of leftRows, then of rightRows; the other way round for a RIGHT JOIN. */
    static void joinRows(
            JoinOutput output,
            List<Value[]> leftRows,
            List<Value[]> rightRows,
            int leftWidth,
            int rightWidth,
            Statement.JoinType joinType
    ) {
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
                Value key = equi.keyOf(rr[equi.rightIndex - leftWidth]);
                if (!key.isNull()) {
                    rightRowsByKey.computeIfAbsent(key, k -> new ArrayList<>(2)).add(rr);
                }
            }
        }
        for (Value[] lr : leftRows) {
            // a NULL key is not in the map
            List<Value[]> candidates = equi == null ? rightRows : rightRowsByKey.getOrDefault(equi.keyOf(lr[equi.leftIndex]), List.of());
            if (!joinLeftRow(output, lr, candidates, joinType, rightWidth)) {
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
    private List<Value[]> lockRows(Transaction tx, TableMetadata meta, RowContext.SchemaLayout layout, List<RecordId> rids,
                                   Statement.LockWait wait) {
        List<Value[]> rows = new ArrayList<>(rids.size());
        for (RecordId rid : rids) {
            tx.getLimit().check();
            SeonDatabase.LockedRow locked = db.lockAndResolveForWrite(tx, meta, rid, wait);
            if (locked != null) {
                rows.add(valuesOf(locked, rid, meta, layout));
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
        int rowIdSlot = IndexPlanner.rowIdJoinSlot(output.layout, leftWidth, output.on);
        if (rowIdSlot >= 0) {
            best = new JoinMatches(new ArrayList<>(leftRows.size()), new HashMap<>(), leftRows.size());
            for (Value[] lr : leftRows) {
                RecordId place = IndexPlanner.placeOf(lr[rowIdSlot], rightMeta);
                IndexKey key = place == null ? null : new IndexKey(lr[rowIdSlot]);
                best.leftKeys().add(key);
                if (key != null) {
                    best.ridsByKey().putIfAbsent(key, List.of(place));
                }
            }
        }
        for (IndexPlanner.JoinLookup lookup : best != null ? List.<IndexPlanner.JoinLookup>of()
                : indexPlanner.planJoin(rightMeta, output.layout, leftWidth, output.on)) {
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
            if (!joinLeftRow(output, leftRows.get(i), candidates, joinType, output.layout.size() - leftWidth)) {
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
                List<RecordId> rids = lookup.read(key, maxReads + 1);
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

    private static EquiJoinKeys extractEquiJoinKeys(Expr on, RowContext.SchemaLayout layout, int leftWidth) {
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
                DataType leftType = layout.getSlots().get(lIdx).type();
                DataType rightType = layout.getSlots().get(rIdx).type();
                boolean isTextAndBytes = !Value.sameFamily(leftType, rightType);
                if (isTextAndBytes && !IndexPlanner.isSameKey(leftType, rightType) && !IndexPlanner.isSameKey(rightType, leftType)) {
                    // mixed families never hash-match (e.g. VARCHAR vs INT); compareTo in a nested loop still converts
                    return null;
                }
                if (lIdx < leftWidth && rIdx >= leftWidth) {
                    return new EquiJoinKeys(lIdx, rIdx, isTextAndBytes);
                }
                if (rIdx < leftWidth && lIdx >= leftWidth) {
                    return new EquiJoinKeys(rIdx, lIdx, isTextAndBytes);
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
    static Aggregation planEarly(Statement.SelectStmt stmt, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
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
        TempTables.Budget budget = evaluator.budget(aggregation.items().size());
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
            if (budget != null) {
                budget.add(out);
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
    static Long orderByPosition(Expr expr) {
        if (expr instanceof Expr.Literal lit
                && (lit.value().getType() == DataType.INT || lit.value().getType() == DataType.BIGINT)
                && !lit.value().isNull()) {
            return lit.value().asLong();
        }
        return null;
    }

    static List<Statement.SelectItem> expandSelectItems(List<Statement.SelectItem> items, RowContext.SchemaLayout layout) {
        List<Statement.SelectItem> expanded = new ArrayList<>();
        for (Statement.SelectItem item : items) {
            if (item.allColumns()) {
                List<RowContext.ColumnSlot> slots = layout.getSlotsForQualifier(item.tableQualifier());
                if (slots.isEmpty() && item.tableQualifier() != null) {
                    throw new SeonSqlException(SqlState.TABLE_NOT_FOUND,
                            "Missing FROM-clause entry for table: " + item.tableQualifier());
                }
                if (slots.isEmpty()) {
                    throw new SeonSqlException(SqlState.SYNTAX_ERROR, "SELECT * needs a FROM clause");
                }
                for (RowContext.ColumnSlot slot : slots) {
                    String qual = slot.alias() != null ? slot.alias() : slot.tableName();
                    Expr.ColumnRef ref = new Expr.ColumnRef(qual, slot.columnName());
                    boolean isNamed = !layout.hasDerivedTable() || layout.tryResolve(qual, slot.columnName()) == slot.index();
                    expanded.add(new Statement.SelectItem(isNamed ? ref : new Expr.BoundColumn(ref, slot.index()),
                            slot.columnName(), false, null));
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
            if (expr instanceof Expr.BoundColumn || expr instanceof Expr.ColumnRef && !outerColumn) {
                int idx = expr instanceof Expr.ColumnRef ref ? layout.resolve(ref.qualifier(), ref.columnName())
                        : ((Expr.BoundColumn) expr).slot();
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

    DataType inferExprType(Expr expr, RowContext.SchemaLayout layout) {
        if (expr instanceof Expr.ColumnRef ref) {
            int idx = layout.tryResolve(ref.qualifier(), ref.columnName());
            return idx < 0 ? DataType.VARCHAR : layout.getSlots().get(idx).type();
        }
        if (expr instanceof Expr.BoundColumn c && c.slot() >= 0) {
            return layout.getSlots().get(c.slot()).type();
        }
        if (expr instanceof Expr.WindowCall w) {
            return switch (w.call().name()) {
                case "ROW_NUMBER", "RANK", "DENSE_RANK", "NTILE" -> DataType.BIGINT;
                case "PERCENT_RANK", "CUME_DIST" -> DataType.DOUBLE;
                case "LAG", "LEAD", "FIRST_VALUE", "LAST_VALUE", "NTH_VALUE" -> inferExprType(w.call().args().get(0), layout);
                default -> inferExprType(w.call(), layout);
            };
        }
        if (expr instanceof Expr.CaseExpr c) {
            List<Expr> results = new ArrayList<>(c.whenClauses().stream().map(Expr.WhenClause::result).toList());
            if (c.elseExpr() != null) {
                results.add(c.elseExpr());
            }
            return commonType(results, layout);
        }
        if (expr instanceof Expr.FunctionCall fn) {
            return switch (fn.name()) {
                case "COUNT" -> DataType.BIGINT;
                case "SUM" -> DataType.DECIMAL;
                case "MIN", "MAX" -> commonType(fn.args(), layout);
                case "AVG", "STDDEV", "STDDEV_SAMP", "STDDEV_POP", "VARIANCE", "VAR_SAMP", "VAR_POP" -> DataType.DOUBLE;
                case "EVERY", "BOOL_AND", "ANY", "SOME", "BOOL_OR" -> DataType.BOOLEAN;
                case "LISTAGG" -> DataType.VARCHAR;
                default -> ScalarFunctions.typeOf(fn, exprs -> commonType(exprs, layout));
            };
        }
        if (expr instanceof Expr.Binary b) {
            return switch (b.op()) {
                case "||" -> DataType.VARCHAR;
                case "+", "-", "*", "/", "%" -> {
                    DataType left = inferExprType(b.left(), layout);
                    DataType right = inferExprType(b.right(), layout);
                    DataType type = ScalarFunctions.commonType(left, right);
                    // arithmetic on DECIMAL and DOUBLE gives DECIMAL, unlike the common type
                    yield type == DataType.DOUBLE && (left == DataType.DECIMAL || right == DataType.DECIMAL) ? DataType.DECIMAL : type;
                }
                default -> DataType.BOOLEAN;
            };
        }
        if (expr instanceof Expr.Unary u) {
            return "NOT".equals(u.op()) ? DataType.BOOLEAN : inferExprType(u.expr(), layout);
        }
        if (expr instanceof Expr.IsNull || expr instanceof Expr.IsTruth || expr instanceof Expr.Between || expr instanceof Expr.Like
                || expr instanceof Expr.InList || expr instanceof Expr.InSubquery || expr instanceof Expr.ExistsSubquery
                || expr instanceof Expr.Quantified) {
            return DataType.BOOLEAN;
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
        DataType common = null;
        for (Expr expr : exprs) {
            if (!(expr instanceof Expr.Literal lit) || !lit.value().isNull()) {
                DataType type = inferExprType(expr, layout);
                common = common == null ? type : ScalarFunctions.commonType(common, type);
            }
        }
        return common == null ? DataType.VARCHAR : common;
    }

    static String inferLabel(Expr expr, int index) {
        if (expr instanceof Expr.ColumnRef ref) {
            return ref.columnName();
        }
        if (expr instanceof Expr.FunctionCall fn) {
            return fn.name().toLowerCase() + "_" + (index + 1);
        }
        if (expr instanceof Expr.OrderedCall ordered) {
            return inferLabel(ordered.call(), index);
        }
        if (expr instanceof Expr.WindowCall window) {
            return inferLabel(window.call(), index);
        }
        return "col_" + (index + 1);
    }

    /**
     * Reads a page at a time and passes on each row WHERE holds for before it evaluates the next one.
     * @param columns that onMatch needs of a row, null for all
     * @param isUniqueKeySet the caller writes unique keys row by row, so the row order must not change
     * @param onMatch gets the reader at the match and returns false to stop; row and values may be kept, the reader not
     */
    void forEachMatch(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            ExprEvaluator evaluator,
            BitSet columns,
            boolean isUniqueKeySet,
            Predicate<MatchReader> onMatch
    ) {
        forEachMatch(meta, tx, layout, where, null, null, evaluator, columns, isUniqueKeySet, onMatch);
    }

    /**
     * @param located places of all rows that can match, in heap order, or null when they are not known
     * @param implied gives a condition that leaves out more rows than WHERE, without a change to the order of the others; null for none
     */
    private void forEachMatch(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            List<RecordId> located,
            Supplier<Expr> implied,
            ExprEvaluator evaluator,
            BitSet columns,
            boolean isUniqueKeySet,
            Predicate<MatchReader> onMatch
    ) {
        IndexPlanner.Conditions conditions = where == null && implied == null ? null
                : new IndexPlanner.Conditions(meta, layout, where, implied, evaluator);
        IndexPlanner.IndexScan scan = located != null ? IndexPlanner.IndexScan.ofRows(located)
                : conditions == null || where == null && conditions.implied() == null ? null
                : indexPlanner.planWithSubquery(conditions, isUniqueKeySet, Integer.MAX_VALUE);
        Expr condition = conditions == null || scan != null && scan.isBest() ? where : and(where, conditions.implied());
        MatchReader matches = new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, condition, evaluator, columns);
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
        if (scan.isKeyOrdered() && evaluator.isHeapOrdered()) {
            rids.sort(null);
        }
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
     * @param rows places of all rows that can match, in heap order, or null when they are not known
     * @implNote reading between locks stretches the time they are gathered in, and with it deadlocks between statements
     */
    private void forEachMatchToLock(
            TableMetadata meta,
            Transaction tx,
            RowContext.SchemaLayout layout,
            Expr where,
            List<RecordId> rows,
            ExprEvaluator evaluator,
            boolean isUniqueKeySet,
            BiPredicate<RecordId, RowContext> onMatch
    ) {
        // what WHERE does to sequences and locks must stay in turn with what onMatch does to them
        if (ExprEvaluator.containsNextValue(where) || needsWriter(where)) {
            forEachMatch(meta, tx, layout, where, rows, null, evaluator, null, isUniqueKeySet, match -> onMatch.test(match.rid(), match.row()));
            return;
        }
        List<LocatedRow> located = new ArrayList<>();
        RuntimeException failure = null;
        try {
            forEachMatch(meta, tx, layout, where, rows, null, evaluator, null, isUniqueKeySet,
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

    /** @return true when row has a key without NULL in the columns, and other, unless it is null, has not the same */
    private static boolean isKeyOnlyIn(Value[] row, Value[] other, int[] columns) {
        boolean isDifferent = other == null;
        for (int column : columns) {
            if (row[column].isNull()) {
                return false;
            }
            isDifferent = isDifferent || other[column].isNull() || row[column].compareTo(other[column]) != 0;
        }
        return isDifferent;
    }

    private static SeonSqlException foreignKeyViolation(OutgoingKey key, Value[] row) {
        String child = key.child().getTableName();
        String values = Arrays.stream(key.columns()).mapToObj(c -> row[c].toString()).collect(Collectors.joining(", "));
        return new SeonSqlException(SqlState.FOREIGN_KEY_VIOLATION, "Foreign key constraint violation: \"" + key.fk().nameIn(child) + ": "
                + child + " (" + String.join(", ", key.fk().getColumnNames()) + ") = (" + values + ") is not in "
                + key.parent().table().getTableName() + "\"");
    }

    /** @param oldRow the row before an UPDATE (an unchanged FK value is not re-checked), null for INSERT */
    private void validateForeignKeys(List<OutgoingKey> keys, FkScope scope, Value[] row, Value[] oldRow, Transaction tx) {
        for (int i = 0; i < keys.size(); i++) {
            OutgoingKey key = keys.get(i);
            if (key.scope() != scope || !isKeyOnlyIn(row, oldRow, key.columns())) {
                continue;
            }
            KeyLookup parent = key.parent();
            db.acquireStatementReadLock(tx, parent.table().getTableName());
            if (!existsKey(parent, parent.keyFrom(row, key.columns()), tx, scope == FkScope.OTHER_TABLES)) {
                throw foreignKeyViolation(key, row);
            }
        }
    }

    /** @param key null for one that no row can have */
    private boolean existsKey(KeyLookup lookup, IndexKey key, Transaction tx, boolean lockShared) {
        if (key == null) {
            return false;
        }
        // Use a fresh latest snapshot so FK checks observe rows committed while waiting for row locks
        Snapshot snap = db.getTransactionManager().takeSnapshot(tx.getTxId());
        try {
            VisibleRows rows = db.openRows(lookup.table(), snap);
            BPlusTree tree = treeOf(lookup);
            if (tree != null) {
                for (BPlusTree.KeyRange range : lookup.indexRanges(tree, key)) {
                    if (readIndex(tree, range, rows, tx, () -> findKey(lookup, rows, key, tx, lockShared))) {
                        return true;
                    }
                }
                return false;
            }
            for (int pageId : lookup.table().getPageIds()) {
                tx.getLimit().check();
                rows.loadPage(pageId);
                if (findKey(lookup, rows, key, tx, lockShared)) {
                    return true;
                }
            }
            return false;
        } finally {
            db.getTransactionManager().releaseSnapshot(snap);
        }
    }

    private BPlusTree treeOf(KeyLookup lookup) {
        return lookup.index() == null ? null : db.getIndexesForTable(lookup.table().getTableName()).get(lookup.index());
    }

    /** @return true as soon as isDone is, which is asked each time more rows of the range were loaded */
    private static boolean readIndex(BPlusTree tree, BPlusTree.KeyRange range, VisibleRows rows, Transaction tx, BooleanSupplier isDone) {
        BPlusTree.Batch batch = null;
        do {
            tx.getLimit().check();
            batch = tree.read(range, batch == null ? null : batch.last(), false, 64);
            for (int next = 0; next < batch.rids().size(); ) {
                next = rows.loadRows(batch.rids(), next);
                if (isDone.getAsBoolean()) {
                    return true;
                }
            }
        } while (!batch.isLast());
        return false;
    }

    /** @return true when one of the rows just loaded has the key and, with lockShared, is locked and still there */
    private boolean findKey(KeyLookup lookup, VisibleRows rows, IndexKey key, Transaction tx, boolean lockShared) {
        while (rows.next()) {
            if (!lookup.isAt(rows.row(), key)) {
                continue;
            }
            if (!lockShared) {
                return true;
            }
            String table = lookup.table().getTableName();
            RecordId rid = rows.rid();
            db.acquireRowLock(tx, table, rid, RowLockMode.SHARED);
            // Re-check latest committed state after acquiring SHARED row lock so concurrent parent DELETE cannot race
            var latest = MvccVersionStore.latestCommittedOrSelf(
                    db.getVersionStore().getHead(table, rid), tx.getTxId(), db.getTransactionManager());
            if (latest == null || !latest.deleted()) {
                return true;
            }
        }
        return false;
    }

    /** @return those of the wanted keys that a row snap sees has */
    private Set<IndexKey> findKeys(KeyLookup lookup, Set<IndexKey> wanted, Snapshot snap, Transaction tx) {
        Set<IndexKey> found = new HashSet<>();
        forEachRowWithKey(lookup, wanted, snap, tx, (key, rid) -> {
            if (!found.contains(key)) {
                found.add(new IndexKey(key.getValues().clone()));
            }
            return found.size() < wanted.size();
        });
        return found;
    }

    /**
     * Goes through the rows that snap sees and that have a wanted key, by index if that reads fewer pages.
     * @param action gets a key that is only valid during the call; returns false to stop
     */
    private void forEachRowWithKey(KeyLookup lookup, Set<IndexKey> wanted, Snapshot snap, Transaction tx,
                                   BiPredicate<IndexKey, RecordId> action) {
        VisibleRows rows = db.openRows(lookup.table(), snap);
        BPlusTree tree = treeOf(lookup);
        if (tree != null && wanted.size() <= lookup.table().pageCount()) {
            for (IndexKey key : wanted) {
                for (BPlusTree.KeyRange range : lookup.indexRanges(tree, key)) {
                    boolean isStopped = readIndex(tree, range, rows, tx, () -> {
                        while (rows.next()) {
                            if (lookup.isAt(rows.row(), key) && !action.test(key, rows.rid())) {
                                return true;
                            }
                        }
                        return false;
                    });
                    if (isStopped) {
                        return;
                    }
                }
            }
            return;
        }
        int[] columns = lookup.columns();
        Value[] values = new Value[columns.length];
        IndexKey probe = new IndexKey(values);
        for (int pageId : lookup.table().getPageIds()) {
            tx.getLimit().check();
            rows.loadPage(pageId);
            while (rows.next()) {
                for (int i = 0; i < columns.length; i++) {
                    values[i] = lookup.valueOf(rows.row(), i);
                }
                if (wanted.contains(probe) && !action.test(probe, rows.rid())) {
                    return;
                }
            }
        }
    }

    private static int toIntIdentity(long nextId) {
        try {
            return Math.toIntExact(nextId);
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Identity value " + nextId + " out of range for INT", e);
        }
    }

    static Value resolveDefaultValue(ColumnDefinition col) {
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
        if (col.getType() == DataType.TIME && "CURRENT_TIME".equals(lit)) {
            return ColumnAssignment.assign(Value.ofTime(LocalTime.now()), col);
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
                            "Check constraint violation: \"" + checks.get(i).name() + ": " + meta.getTableName() + "\"");
                }
            }
            isFirstRow = false;
        }
    }

    QueryResult executeVirtualSequencesQuery() {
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

    /**
     * A change that is applied once every row of the statement was read.
     * @param locked null for a row to insert, which has no oldValues either; newValues are null for one to delete
     */
    private record PendingChange(SeonDatabase.LockedRow locked, Value[] oldValues, Value[] newValues) {
    }

    /** One assignment of an UPDATE; slot is -1 for an unknown column, which fails when a row is updated. */
    private record BoundSet(String columnName, int slot, Expr value) {
    }

    /** @param places of the rows a condition on _rowid_ holds for, null for unknown; rest is what else WHERE asks for */
    private record RowIdMatches(List<RecordId> places, Expr rest) {
    }

    /** @param targets slots that INSERT gives values to, null for the other kinds */
    private record BoundAction(Statement.MergeAction.Kind kind, Expr condition, List<BoundSet> sets, int[] targets, List<Expr> values) {
    }

    /** @param projected place in the select list the value comes from, or -1 to evaluate expr */
    private record OrderKey(int projected, Expr expr, boolean ascending, Boolean nullsFirst) {
    }

    private record EquiJoinKeys(int leftIndex, int rightIndex, boolean isTextAndBytes) {
        Value keyOf(Value v) {
            return isTextAndBytes ? v.textAsBytes() : v;
        }
    }

    /** What an index has for the left rows of a join; a key is null where no right row can match. */
    private record JoinMatches(List<IndexKey> leftKeys, Map<IndexKey, List<RecordId>> ridsByKey, int found) {
    }

    record ProjectedRow(Value[] values, RowContext context, Aggregation.Group group) {
    }
}

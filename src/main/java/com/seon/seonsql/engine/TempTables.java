package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.TempRows;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.ColumnAssignment;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * Global temporary tables of one database, by which Hibernate changes joined tables in bulk.
 * The definitions are only in memory, and each transaction sees no rows but its own.
 */
final class TempTables {
    private static final int[] NO_PLACES = {};

    private final Map<String, TableMetadata> definitions = new ConcurrentHashMap<>();

    /** @return null when there is no temporary table of that name; there is no other table then that has it */
    TableMetadata find(String name) {
        return definitions.isEmpty() ? null : definitions.get(name.toLowerCase());
    }

    /** @return the temporary table whose rows stmt changes, else null */
    TableMetadata targetOf(Statement stmt) {
        if (definitions.isEmpty()) {
            return null;
        }
        return switch (stmt) {
            case Statement.InsertStmt s -> find(s.tableName());
            case Statement.UpdateStmt s -> find(s.tableName());
            case Statement.DeleteStmt s -> find(s.tableName());
            default -> null;
        };
    }

    /** @throws SeonSqlException 0A000 when name is a temporary table */
    void refuse(String name) {
        if (find(name) != null) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Not supported for a global temporary table: " + name);
        }
    }

    QueryResult create(Statement.CreateTableStmt stmt, SeonDatabase db, Transaction tx) {
        // CREATE TABLE holds this lock exclusively until it commits, so only one of the two gets the name
        db.acquireStatementReadLock(tx, stmt.tableName());
        if (tx.hasWriteLock(stmt.tableName()) && !db.getCatalog().hasTable(stmt.tableName()) && find(stmt.tableName()) == null) {
            // a rollback brings that table back, and then two tables would have the name
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "Commit the DROP TABLE before a global temporary table takes the name " + stmt.tableName());
        }
        if (!stmt.foreignKeys().isEmpty() || !stmt.uniqueConstraints().isEmpty() || !stmt.checks().isEmpty()
                || stmt.columns().stream().anyMatch(col -> col.isUnique() && !col.isPrimaryKey())) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "A global temporary table has no constraints but PRIMARY KEY and NOT NULL: " + stmt.tableName());
        }
        TableMetadata table = new TableMetadata(stmt.tableName(), stmt.columns(), stmt.primaryKeyColumns(), List.of(), List.of(), List.of(), 0L);
        table.declaredNames(stmt.primaryKeyColumns());
        stmt.columns().forEach(QueryExecutor::resolveDefaultValue);
        if (db.getCatalog().hasTable(stmt.tableName()) || definitions.putIfAbsent(stmt.tableName().toLowerCase(), table) != null) {
            if (!stmt.ifNotExists()) {
                throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Table already exists: " + stmt.tableName());
            }
        }
        return QueryResult.ofUpdate(0);
    }

    /** Defines the tables of an instance that this one replaces, except those whose name the catalog has. */
    void takeOver(TempTables replaced, CatalogManager catalog) {
        replaced.definitions.forEach((name, table) -> {
            if (!catalog.hasTable(name)) {
                definitions.put(name, table);
            }
        });
    }

    /** Forgets the tables whose name the catalog has now. */
    void giveWayTo(CatalogManager catalog) {
        definitions.keySet().removeIf(catalog::hasTable);
    }

    /** Transactions that use the table keep their rows until they name it again. @return false when there is none */
    boolean drop(String name) {
        return definitions.remove(name.toLowerCase()) != null;
    }

    /** Runs an INSERT, UPDATE or DELETE on a table that targetOf returned. */
    static QueryResult execute(TableMetadata table, Statement stmt, QueryExecutor executor, Transaction tx, List<Value> params) {
        ExprEvaluator evaluator = new ExprEvaluator(executor, tx, params);
        return switch (stmt) {
            case Statement.InsertStmt insert when insert.source() != null -> {
                int width = insert.columns().isEmpty() ? table.getColumns().size() : insert.columns().size();
                yield insertRows(table, insert.columns(), executor.readInsertSource(insert.source(), width, tx, params, bytesLeft(tx)), tx);
            }
            case Statement.InsertStmt insert -> {
                List<Value[]> rows = new ArrayList<>(insert.rows().size());
                Budget budget = new Budget(bytesLeft(tx), table.getColumns().size());
                for (List<Expr> exprs : insert.rows()) {
                    tx.getLimit().checkAt(rows.size());
                    Value[] row = new Value[exprs.size()];
                    for (int i = 0; i < row.length; i++) {
                        row[i] = exprs.get(i) instanceof Expr.DefaultExpr ? null : evaluator.eval(exprs.get(i), null);
                    }
                    budget.add(row);
                    rows.add(row);
                }
                yield insertRows(table, insert.columns(), rows, tx);
            }
            case Statement.UpdateStmt update -> change(table, update.alias(), update.where(), update.assignments(), evaluator, tx);
            case Statement.DeleteStmt delete -> change(table, delete.alias(), delete.where(), null, evaluator, tx);
            default -> throw new IllegalArgumentException(stmt.toString());
        };
    }

    /**
     * Adds rows that are computed already, for INSERT .. VALUES and INSERT .. SELECT alike.
     * @param columns the ones that rows have values for, empty for all of the table
     * @param rows are not kept; a value is null for DEFAULT, and a row without values has only defaults
     */
    static QueryResult insertRows(TableMetadata table, List<String> columns, List<Value[]> rows, Transaction tx) {
        List<ColumnDefinition> all = table.getColumns();
        int[] slots = columns.isEmpty() ? IntStream.range(0, all.size()).toArray()
                : columns.stream().mapToInt(name -> all.indexOf(table.getColumn(name))).toArray();
        TempRows.Table target = rowsOf(table, tx);
        List<Value> identities = new ArrayList<>();
        List<Integer> places = new ArrayList<>(rows.size());
        List<Value[]> added = new ArrayList<>(rows.size());
        Budget budget = new Budget(bytesLeft(tx), all.size());
        for (Value[] given : rows) {
            tx.getLimit().checkAt(added.size());
            if (given.length != 0 && given.length != slots.length) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Column count does not match value count");
            }
            Value[] row = new Value[all.size()];
            for (int i = 0; i < given.length; i++) {
                row[slots[i]] = given[i] == null ? null : ColumnAssignment.assign(given[i], all.get(slots[i]));
            }
            for (int i = 0; i < row.length; i++) {
                ColumnDefinition col = all.get(i);
                if (col.isAutoIncrement()) {
                    if (row[i] == null || row[i].isNull()) {
                        row[i] = ColumnAssignment.assign(Value.ofBigInt(target.nextIdentity()), col);
                    } else {
                        target.skipIdentity(row[i].asLong());
                    }
                    identities.add(row[i]);
                }
                row[i] = notNull(row[i] == null ? QueryExecutor.resolveDefaultValue(col) : row[i], col);
            }
            budget.add(target.bytesOf(row));
            places.add(target.size() + added.size());
            added.add(row);
        }
        write(table, target, places, added);
        return QueryResult.ofUpdate(added.size(), identities);
    }

    /** @param assignments null to delete the rows */
    private static QueryResult change(TableMetadata table, String alias, Expr where, List<Statement.SetClause> assignments,
                                      ExprEvaluator evaluator, Transaction tx) {
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(table.getTableName(), alias, table.getColumns());
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        Expr condition = binder.bind(where);
        int[] slots = new int[assignments == null ? 0 : assignments.size()];
        Expr[] values = new Expr[slots.length];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = table.getColumns().indexOf(table.getColumn(assignments.get(i).columnName()));
            values[i] = binder.bind(assignments.get(i).value());
        }
        TempRows.Table target = rowsOf(table, tx);
        int[] found = lookUp(table, target, layout, where, evaluator);
        List<Integer> places = new ArrayList<>();
        List<Value[]> after = new ArrayList<>();
        Budget budget = new Budget(bytesLeft(tx), table.getColumns().size());
        for (int i = 0; i < (found == null ? target.size() : found.length); i++) {
            tx.getLimit().checkAt(i);
            int place = found == null ? i : found[i];
            Value[] old = target.row(place);
            RowContext row = old == null ? null : new RowContext(layout, old);
            if (row == null || !evaluator.evalBoolean(condition, row)) {
                continue;
            }
            Value[] changed = assignments == null ? null : old.clone();
            for (int j = 0; j < slots.length; j++) {
                ColumnDefinition col = table.getColumns().get(slots[j]);
                changed[slots[j]] = notNull(values[j] instanceof Expr.DefaultExpr ? QueryExecutor.resolveDefaultValue(col)
                        : ColumnAssignment.assign(evaluator.eval(values[j], row), col), col);
            }
            if (changed != null) {
                budget.add(target.bytesOf(changed));
            }
            places.add(place);
            after.add(changed);
        }
        if (assignments == null) {
            target.write(places, after);
        } else {
            write(table, target, places, after);
        }
        return QueryResult.ofUpdate(places.size());
    }

    /**
     * @param conditions only help to find the rows; the caller checks them again
     * @return rows that the caller may keep but not change
     */
    static List<Value[]> read(TableMetadata table, List<DerivedTable.Condition> conditions, ExprEvaluator evaluator) {
        TempRows held = evaluator.transaction().getTempRows();
        if (held == null) {
            return List.of();
        }
        TempRows.Table rows = rowsOf(table, evaluator.transaction());
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(table.getTableName(), null, table.getColumns());
        Expr where = null;
        for (DerivedTable.Condition condition : conditions) {
            where = QueryExecutor.and(where, DerivedTable.replace(condition.expr(), e -> e instanceof Expr.BoundColumn c && c.slot() >= 0
                    ? new Expr.ColumnRef(null, table.getColumns().get(c.slot()).getName()) : e));
        }
        int[] found = lookUp(table, rows, layout, where, evaluator);
        return found == null ? rows.copyRows() : found.length == 0 ? List.of() : Collections.singletonList(rows.row(found[0]));
    }

    /** @return the place of the row that "=" for the whole primary key leaves, or null when WHERE has no such condition */
    private static int[] lookUp(TableMetadata table, TempRows.Table rows, RowContext.SchemaLayout layout, Expr where, ExprEvaluator evaluator) {
        List<String> keyColumns = table.getPrimaryKeyColumns();
        if (where == null || keyColumns.isEmpty()) {
            return null;
        }
        IndexPlanner.Conditions conditions = new IndexPlanner.Conditions(table, layout, where, evaluator);
        Value[] key = new Value[keyColumns.size()];
        for (int i = 0; i < key.length; i++) {
            key[i] = conditions.of(keyColumns.get(i)).equal();
            if (key[i] == null) {
                return null;
            }
        }
        int place = rows.find(key);
        return place < 0 ? NO_PLACES : new int[] {place};
    }

    private static TempRows.Table rowsOf(TableMetadata table, Transaction tx) {
        return tx.openTempRows().open(table, QueryExecutor.JoinOutput.rowBytes(table.getColumns().size()));
    }

    private static Value notNull(Value v, ColumnDefinition col) {
        if (v.isNull() && !col.isNullable()) {
            throw new SeonSqlException(SqlState.NOT_NULL_VIOLATION, "NULL not allowed for column \"" + col.getName() + "\"");
        }
        return v;
    }

    private static void write(TableMetadata table, TempRows.Table target, List<Integer> places, List<Value[]> rows) {
        Value[] twice = target.write(places, rows);
        if (twice != null) {
            throw SeonDatabase.uniqueViolation(new IndexDefinition("__pk", table.getTableName(), table.getPrimaryKeyColumns(), true),
                    "Duplicate key value: " + new IndexKey(twice), null);
        }
    }

    /** @return memory the statement may add to the rows that the transaction holds already */
    private static long bytesLeft(Transaction tx) {
        return QueryExecutor.JoinOutput.maxBytes() - tx.openTempRows().heldBytes();
    }

    /** Counts the memory of one list of rows while a statement collects them. */
    static final class Budget {
        private final long rowBytes;
        private long bytesLeft;

        Budget(long bytesLeft, int width) {
            this.rowBytes = QueryExecutor.JoinOutput.rowBytes(width);
            this.bytesLeft = bytesLeft;
        }

        /** @param row a value may be null */
        void add(Value[] row) {
            long valueBytes = 0;
            for (Value v : row) {
                valueBytes += v == null ? 0 : v.contentBytes();
            }
            add(valueBytes);
        }

        /** @throws SeonSqlException 53200 when the list gets too large with this row */
        void add(long valueBytes) {
            bytesLeft -= rowBytes + valueBytes;
            if (bytesLeft < 0) {
                throw new SeonSqlException(SqlState.OUT_OF_MEMORY, "Rows of global temporary tables take more than the limit of "
                        + (QueryExecutor.JoinOutput.maxBytes() >> 20) + " MB; change fewer rows at once or raise -Dseonsql.maxJoinMb");
            }
        }
    }
}

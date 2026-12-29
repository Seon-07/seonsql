package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns an expression into one that is cheaper to evaluate on many rows and gives the same values and errors.
 * @implNote made anew by every execution; planning, labels and caches keep the expression as it was written
 */
final class ColumnBinder {
    /** Fewer branches of OR are as fast one by one when an index finds the rows. */
    private static final int MIN_HASHED_BRANCHES = 6;

    private final RowContext.SchemaLayout layout;
    private final ExprEvaluator evaluator;

    /** @param layout the layout of every row the bound expressions are evaluated on */
    ColumnBinder(RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        this.layout = layout;
        this.evaluator = evaluator;
    }

    /** Leaves unknown names and subqueries as they are, so that they fail or run only when a row is read; expr may be null. */
    Expr bind(Expr expr) {
        return switch (expr) {
            case Expr.ColumnRef ref -> {
                int slot = layout.tryResolve(ref.qualifier(), ref.columnName());
                yield slot < 0 && !evaluator.isOuterReference(ref, layout) ? ref : new Expr.BoundColumn(ref, slot);
            }
            case Expr.Binary b -> bindBinary(b);
            case Expr.Unary u -> {
                Expr operand = bind(u.expr());
                yield fold(new Expr.Unary(u.op(), operand), isConstant(operand));
            }
            case Expr.CastExpr c -> {
                Expr operand = bind(c.expr());
                yield fold(new Expr.CastExpr(operand, c.targetType(), c.length(), c.precision(), c.scale()), isConstant(operand));
            }
            case Expr.IsNull n -> new Expr.IsNull(bind(n.expr()), n.negated());
            case Expr.IsTruth t -> new Expr.IsTruth(bind(t.expr()), t.truthValue(), t.negated());
            case Expr.InList in -> {
                Expr left = bind(in.expr());
                yield hashed(new Expr.InList(left, in.values().stream().map(v -> comparable(bind(v), left, true)).toList(), in.negated()));
            }
            case Expr.InSubquery in -> new Expr.InSubquery(bind(in.expr()), in.subquery(), in.negated());
            case Expr.Between b -> {
                Expr operand = bind(b.expr());
                yield new Expr.Between(operand, comparable(bind(b.low()), operand, false), comparable(bind(b.high()), operand, false), b.negated());
            }
            case Expr.Like l ->
                    new Expr.Like(bind(l.expr()), bind(l.pattern()), bind(l.escape()), l.negated(), l.caseInsensitive());
            case Expr.FunctionCall f -> {
                Expr.FunctionCall call = bindArguments(f);
                // COALESCE has to evaluate its arguments one by one
                if (call.isAggregate() || "COALESCE".equals(call.name())) {
                    yield call;
                }
                try {
                    yield ScalarFunctions.bind(call);
                } catch (SeonSqlException e) {
                    yield call;
                }
            }
            case Expr.CaseExpr c -> new Expr.CaseExpr(bind(c.operand()), c.whenClauses().stream()
                    .map(w -> new Expr.WhenClause(bind(w.condition()), bind(w.result()))).toList(), bind(c.elseExpr()));
            case Expr.Quantified q -> new Expr.Quantified(bind(q.expr()), q.op(), q.isAll(), q.subquery());
            case Expr.Row r -> new Expr.Row(r.items().stream().map(this::bind).toList());
            case Expr.OrderedCall o -> new Expr.OrderedCall(bindArguments(o.call()), o.orderBy().stream()
                    .map(item -> new Statement.OrderByItem(bind(item.expr()), item.ascending(), item.nullsFirst())).toList());
            case null, default -> expr;
        };
    }

    private Expr.FunctionCall bindArguments(Expr.FunctionCall f) {
        return new Expr.FunctionCall(f.name(), f.args().stream().map(this::bind).toList(), f.distinct(), f.star());
    }

    /** Walks down the left operands without recursion, so that a long chain fails no sooner than when it is evaluated. */
    private Expr bindBinary(Expr.Binary b) {
        Deque<Expr.Binary> chain = new ArrayDeque<>();
        Expr first = b;
        boolean isLongOr = false;
        while (first instanceof Expr.Binary link) {
            boolean isInsideOr = !chain.isEmpty() && isOr(chain.peek());
            isLongOr = isOr(link) && !isInsideOr && countBranches(link, MIN_HASHED_BRANCHES) == MIN_HASHED_BRANCHES;
            if (isLongOr) {
                break;
            }
            chain.push(link);
            first = link.left();
        }
        Expr bound = isLongOr ? bindBranches(first) : bind(first);
        for (Expr.Binary link : chain) {
            bound = combine(link, bound, bind(link.right()));
        }
        return bound;
    }

    private static boolean isOr(Expr.Binary b) {
        return b.op().equals("OR");
    }

    /** @return number of conditions that OR joins in expr, at most limit */
    private static int countBranches(Expr expr, int limit) {
        int found = 1;
        Expr rest = expr;
        while (found < limit && rest instanceof Expr.Binary b && isOr(b)) {
            found += countBranches(b.right(), limit - found);
            rest = b.left();
        }
        return found;
    }

    /** Binds an OR; branches side by side that compare the same columns with constants become one lookup in a hash set. */
    private Expr bindBranches(Expr or) {
        List<Expr> branches = new ArrayList<>();
        // no recursion: OR written by hand nests as deep as it is long
        Deque<Expr> open = new ArrayDeque<>(List.of(or));
        while (!open.isEmpty()) {
            Expr next = open.pop();
            if (next instanceof Expr.Binary b && isOr(b)) {
                open.push(b.right());
                open.push(b.left());
            } else {
                branches.add(bind(next));
            }
        }
        List<Expr> joined = new ArrayList<>();
        int start = 0;
        while (start < branches.size()) {
            List<Expr> columns = new ArrayList<>();
            Set<List<Value>> keys = new LinkedHashSet<>();
            int end = start;
            while (end < branches.size() && addKey(branches.get(end), columns, keys)) {
                end++;
            }
            if (end - start >= MIN_HASHED_BRANCHES) {
                joined.add(lookup(columns, keys));
            } else {
                end = Math.max(end, start + 1);
                joined.addAll(branches.subList(start, end));
            }
            start = end;
        }
        return SqlParser.anyOf(joined);
    }

    /**
     * @param columns that the branches before this one compare, filled by the first
     * @return false when branch is something else than a comparison of these columns with constants of their kinds
     */
    private boolean addKey(Expr branch, List<Expr> columns, Set<List<Value>> keys) {
        List<Expr> conditions = new ArrayList<>(4);
        IndexPlanner.flattenAnd(branch, conditions);
        boolean isFirst = keys.isEmpty();
        if (!isFirst && conditions.size() != columns.size()) {
            return false;
        }
        Value[] key = new Value[conditions.size()];
        for (int i = 0; i < key.length; i++) {
            if (!(conditions.get(i) instanceof Expr.Binary b) || !b.op().equals("=")) {
                return false;
            }
            boolean isColumnLeft = isConstant(b.right());
            Expr constant = isColumnLeft ? b.right() : b.left();
            // a missing parameter fails when a row is read
            if (!((isColumnLeft ? b.left() : b.right()) instanceof Expr.BoundColumn c) || c.slot() < 0
                    || !isFirst && c.slot() != ((Expr.BoundColumn) columns.get(i)).slot()
                    || !(fold(new Expr.Unary("+", constant), isConstant(constant)) instanceof Expr.Literal known)
                    || !ExprEvaluator.InSet.isHashable(known.value(), typeOf(c))) {
                return false;
            }
            key[i] = known.value();
            if (isFirst) {
                columns.add(c);
            }
        }
        keys.add(Arrays.asList(key));
        return true;
    }

    /** @return whether the values of columns are one of keys, NULL when only a NULL among them leaves that open */
    private Expr lookup(List<Expr> columns, Set<List<Value>> keys) {
        DataType[] types = columns.stream().map(c -> typeOf((Expr.BoundColumn) c)).toArray(DataType[]::new);
        return new Expr.BoundCall(new Expr.FunctionCall("IN", columns, false, false), false, row -> {
            boolean isHashable = true;
            for (int i = 0; i < row.length; i++) {
                isHashable &= ExprEvaluator.InSet.isHashable(row[i], types[i]);
            }
            if (isHashable) {
                return Value.ofBoolean(keys.contains(Arrays.asList(row)));
            }
            boolean isUnknown = false;
            for (List<Value> key : keys) {
                boolean isEqual = true;
                boolean hasNull = false;
                for (int i = 0; isEqual && i < row.length; i++) {
                    hasNull |= row[i].isNull();
                    isEqual = row[i].isNull() || row[i].compareTo(key.get(i)) == 0;
                }
                if (isEqual && !hasNull) {
                    return Value.ofBoolean(true);
                }
                isUnknown |= isEqual;
            }
            return isUnknown ? Value.NULL : Value.ofBoolean(false);
        });
    }

    private DataType typeOf(Expr.BoundColumn column) {
        return layout.getSlots().get(column.slot()).type();
    }

    private Expr combine(Expr.Binary b, Expr left, Expr right) {
        boolean isComparison = switch (b.op()) {
            case "=", "!=", "<>", "<", "<=", ">", ">=", "IS DISTINCT FROM", "IS NOT DISTINCT FROM" -> true;
            default -> false;
        };
        boolean isEquality = b.op().equals("<>") || !(b.op().startsWith("<") || b.op().startsWith(">"));
        Expr bound = isComparison ? new Expr.Binary(b.op(), comparable(left, right, isEquality), comparable(right, left, isEquality))
                : new Expr.Binary(b.op(), left, right);
        return fold(bound, isConstant(left) && isConstant(right));
    }

    static boolean isConstant(Expr expr) {
        return expr instanceof Expr.Literal || expr instanceof Expr.Parameter;
    }

    /** @return the value of an expression of constants; one that fails stays, so that it fails only when a row is read */
    private Expr fold(Expr expr, boolean isConstant) {
        if (!isConstant) {
            return expr;
        }
        try {
            return new Expr.Literal(evaluator.eval(expr, null));
        } catch (RuntimeException e) {
            return expr;
        }
    }

    /** @return a lookup in a hash set when a column is compared with many constants of its kind, else in */
    private Expr hashed(Expr.InList in) {
        if (in.values().size() < 16 || !(in.expr() instanceof Expr.BoundColumn c) || c.slot() < 0
                || !in.values().stream().allMatch(ColumnBinder::isConstant)) {
            return in;
        }
        DataType type = layout.getSlots().get(c.slot()).type();
        Set<Value> values = new HashSet<>(in.values().size() * 2);
        for (Expr constant : in.values()) {
            // a missing parameter fails when a row is read
            Expr known = fold(new Expr.Unary("+", constant), true);
            if (!(known instanceof Expr.Literal lit) || lit.value().isNull() || !Value.sameFamily(lit.value().getType(), type)) {
                return in;
            }
            values.add(lit.value());
        }
        boolean isNegated = in.negated();
        return new Expr.BoundCall(new Expr.FunctionCall("IN", List.of(in.expr()), false, false), true,
                args -> Value.ofBoolean(values.contains(args[0]) != isNegated));
    }

    /** @return expr, or when it is text or bytes that every comparison with other would convert, the converted value */
    private Expr comparable(Expr expr, Expr other, boolean isEquality) {
        DataType type = other instanceof Expr.BoundColumn c && c.slot() >= 0 ? layout.getSlots().get(c.slot()).type()
                : other instanceof Expr.CastExpr c ? c.targetType() : null;
        if (type == null || !isConstant(expr)) {
            return expr;
        }
        try {
            Value v = evaluator.eval(expr, null);
            if (v.getType() == DataType.BINARY && type == DataType.VARCHAR && !v.isNull()) {
                return new Expr.Literal(Value.coerce(v, type));
            }
            if (v.isNull() || v.getType() != DataType.VARCHAR) {
                return expr;
            }
            return switch (type) {
                case DATE, TIMESTAMP -> new Expr.Literal(v.asExactTimestamp());
                case INT, BIGINT, DECIMAL -> new Expr.Literal(Value.ofDecimal(v.asBigDecimal()));
                case TIME -> new Expr.Literal(Value.coerce(v, type));
                case BINARY -> {
                    // the order of the texts of two BINARY values is not that of their bytes
                    Value bytes = isEquality ? Value.binaryEqualTo(v.asString()) : null;
                    yield bytes == null ? expr : new Expr.Literal(bytes);
                }
                default -> expr;
            };
        } catch (RuntimeException e) {
            return expr;
        }
    }

    /**
     * Columns a statement needs from the rows of its own tables, for a reader that leaves out the others.
     * @param layout every table of the statement in FROM order
     * @implNote rows that are ordered by an index also need the slots of IndexPlanner.SortedScan
     */
    static BitSet columnsRead(Statement stmt, RowContext.SchemaLayout layout) {
        BitSet found = new BitSet(layout.size());
        if (!(stmt instanceof Statement.SelectStmt s) || s.forUpdate()) {
            found.set(0, layout.size());
            return found;
        }
        for (Statement.SelectItem item : s.items()) {
            if (item.allColumns()) {
                layout.getSlotsForQualifier(item.tableQualifier()).forEach(slot -> found.set(slot.index()));
            }
        }
        for (Expr root : ExprEvaluator.rowExpressions(s)) {
            ExprEvaluator.forEachNode(root, e -> {
                if (e instanceof Expr.ColumnRef ref) {
                    layout.addSlots(ref.qualifier(), ref.columnName(), found);
                } else if (ExprEvaluator.subqueryOf(e) != null) {
                    found.set(0, layout.size());
                }
            });
        }
        return found;
    }
}

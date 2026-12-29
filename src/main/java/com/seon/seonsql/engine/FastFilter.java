package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.storage.PageBounds;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Checks WHERE on rows of one table as ExprEvaluator does, errors included, but mostly without an object for a row.
 * @implNote the comparisons made on bytes are only moved before conditions that raise no error
 */
final class FastFilter {
    private enum Kind {
        NULL,
        TEXT,
        NUMBER,
        DECIMAL,
        DOUBLE,
        BOOLEAN,
        TIME
    }

    private enum Result {
        FALSE,
        UNKNOWN,
        TRUE
    }

    /** Whole units of a column, both ends included. */
    private record Range(long low, long high) {
        private static final Range ALL = new Range(Long.MIN_VALUE, Long.MAX_VALUE);
        private static final Range NONE = new Range(0, -1);
    }

    /** @param text RowCodec.textKey or binaryKey for TEXT, else null */
    private record Test(Expr condition, int column, Kind kind, boolean isNegated, long low, long high, byte[] text) {
    }

    private final List<ColumnDefinition> columns;
    private final ExprEvaluator evaluator;
    private final Test[] tests;
    /** What tests leave to the evaluator, null for nothing. */
    private final Expr rest;
    private final boolean isRestFallible;
    private final BitSet restColumns = new BitSet();
    private final int[] restSlots;
    private final boolean isRowIdRead;
    /** Where the rows come from, null when rest does not read their _rowid_. */
    private VisibleRows located;
    /** Holds the columns of rest for the row that was checked last. */
    private final Value[] values;
    private final RowContext candidate;
    /** The boxes that belong to tests, null where there are none; null as a whole when no page may be skipped. */
    private PageBounds.Column[] boxes;
    /** The test whose numbers are measured on the current page, null for none; it is checked first and so for every row. */
    private Test measured;
    private long least;
    private long most;
    private boolean isBounded;

    /**
     * @param where bound to layout by ColumnBinder, null for no condition
     * @param columns of the only table of layout, behind which it may have a slot for _rowid_
     */
    FastFilter(Expr where, List<ColumnDefinition> columns, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        this.columns = columns;
        this.evaluator = evaluator;
        this.values = new Value[columns.size() + (layout.endsWithRowId() ? 1 : 0)];
        this.candidate = new RowContext(layout, values, evaluator.scope());
        List<Expr> conditions = new ArrayList<>();
        if (where != null) {
            IndexPlanner.flattenAnd(where, conditions);
        }
        ErrorFreeCheck check = conditions.size() > 1 ? new ErrorFreeCheck(layout, layout.size(), evaluator) : null;
        List<Test> found = new ArrayList<>(conditions.size());
        Expr left = null;
        boolean canFail = false;
        for (Expr condition : conditions) {
            Test test = canFail ? null : testOf(condition);
            if (test != null) {
                found.add(test);
                continue;
            }
            left = left == null ? condition : new Expr.Binary("AND", left, condition);
            canFail = canFail || (check != null && !check.isCondition(condition));
        }
        this.tests = found.toArray(Test[]::new);
        this.rest = left;
        this.isRestFallible = canFail;
        ExprEvaluator.forEachNode(rest, e -> {
            if (e instanceof Expr.BoundColumn c && c.slot() >= 0) {
                restColumns.set(c.slot());
            } else if (ExprEvaluator.subqueryOf(e) != null) {
                restColumns.set(0, values.length);
            }
        });
        this.isRowIdRead = restColumns.get(columns.size());
        restColumns.clear(columns.size());
        this.restSlots = slots(restColumns);
    }

    void readRowIdsFrom(VisibleRows rows) {
        located = isRowIdRead ? rows : null;
    }

    /** @return number of predicates compiled to zero-allocation page/row-reader fast tests */
    int fastTestCount() {
        return tests.length;
    }

    /** @return true when at least one predicate can skip whole 4KB pages via PageBounds min/max */
    boolean canSkipPages() {
        if (isRestFallible) {
            return false;
        }
        for (Test t : tests) {
            if (hasBounds(t.kind)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBounds(Kind kind) {
        return kind == Kind.NUMBER || kind == Kind.DECIMAL || kind == Kind.TIME;
    }

    /** @return null when no condition is left for the generic ExprEvaluator */
    boolean hasFallbackRest() {
        return rest != null;
    }

    static int[] slots(BitSet columns) {
        int[] slots = new int[columns.cardinality()];
        for (int i = 0, next = columns.nextSetBit(0); next >= 0; next = columns.nextSetBit(next + 1)) {
            slots[i++] = next;
        }
        return slots;
    }

    boolean matches(RowReader row) {
        boolean isUnknown = false;
        for (Test test : tests) {
            Result result = check(test, row);
            if (result == Result.FALSE) {
                return false;
            }
            isUnknown |= result == Result.UNKNOWN;
        }
        // NULL AND x is evaluated to the end, for x may be an error
        if (rest == null || (isUnknown && !isRestFallible)) {
            return !isUnknown;
        }
        row.values(restSlots, values, 0);
        if (located != null) {
            values[columns.size()] = Value.ofBigInt(located.rid().asLong());
        }
        return evaluator.evalBoolean(rest, candidate) && !isUnknown;
    }

    /** Lets isExcluded answer from the bounds of a table with so many pages, unless a skipped row could have been an error. */
    void useBounds(PageBounds bounds, int pageCount) {
        if (isRestFallible) {
            return;
        }
        for (int i = 0; i < tests.length; i++) {
            PageBounds.Column box = hasBounds(tests[i].kind) ? bounds.of(tests[i].column, pageCount) : null;
            if (box != null) {
                boxes = boxes == null ? new PageBounds.Column[tests.length] : boxes;
                boxes[i] = box;
            }
        }
    }

    /**
     * Must be asked right before the page is loaded, for rows of a snapshot that was taken before.
     * @return true when no row of the page matches
     */
    boolean isExcluded(int pageId) {
        measured = null;
        int unknown = -1;
        for (int i = 0; boxes != null && i < boxes.length; i++) {
            PageBounds.Answer answer = boxes[i] == null ? PageBounds.Answer.MAY_MATCH
                    : boxes[i].look(pageId, tests[i].low, tests[i].high, tests[i].isNegated);
            if (answer == PageBounds.Answer.EXCLUDED) {
                return true;
            }
            unknown = answer == PageBounds.Answer.UNKNOWN && unknown < 0 ? i : unknown;
        }
        if (unknown >= 0) {
            measured = tests[unknown];
            tests[unknown] = tests[0];
            tests[0] = measured;
            PageBounds.Column box = boxes[unknown];
            boxes[unknown] = boxes[0];
            boxes[0] = box;
            least = Long.MAX_VALUE;
            most = Long.MIN_VALUE;
            isBounded = true;
        }
        return false;
    }

    /** @return the column to measure on the page that isExcluded was asked for, null for none */
    PageBounds.Column measured() {
        return measured == null ? null : boxes[0];
    }

    /** Measures a row that matches is not asked for; null for one that cannot be read. */
    void measure(RowReader row) {
        if (row == null) {
            isBounded = false;
        } else {
            check(measured, row);
        }
    }

    /** Must run once every row of the page was given to matches or measure. */
    void fillBox(int pageId, long ticket) {
        if (boxes[0].fill(pageId, ticket, least, most, isBounded)) {
            boxes[0].dropUnlessUseful(measured.low, measured.high, measured.isNegated);
        }
        measured = null;
    }

    /** @return the columns that valueOf has for a row that matches */
    BitSet columnsRead() {
        return restColumns;
    }

    Value valueOf(int column) {
        return values[column];
    }

    private Result check(Test test, RowReader row) {
        int column = test.column;
        boolean isNull = row.isNull(column);
        if (test.kind == Kind.NULL) {
            return isNull != test.isNegated ? Result.TRUE : Result.FALSE;
        }
        if (isNull) {
            return Result.UNKNOWN;
        }
        if (test.kind == Kind.DECIMAL && !row.isLong(column)) {
            isBounded = false;
            values[column] = row.value(column);
            return evaluator.evalBoolean(test.condition, candidate) ? Result.TRUE : Result.FALSE;
        }
        boolean holds;
        if (test.kind == Kind.TEXT) {
            holds = row.textEquals(column, test.text);
        } else {
            long n = switch (test.kind) {
                case DOUBLE -> ordered(row.doubleValue(column));
                case BOOLEAN -> row.booleanValue(column) ? 1 : 0;
                case TIME -> row.timeValue(column);
                default -> row.longValue(column);
            };
            holds = n >= test.low && n <= test.high;
            if (test == measured) {
                least = Math.min(least, n);
                most = Math.max(most, n);
            }
        }
        return holds != test.isNegated ? Result.TRUE : Result.FALSE;
    }

    /** @return null for a condition that has to be evaluated */
    private Test testOf(Expr condition) {
        try {
            return switch (condition) {
                case Expr.IsNull n when isColumn(n.expr()) ->
                        new Test(condition, ((Expr.BoundColumn) n.expr()).slot(), Kind.NULL, n.negated(), 0, 0, null);
                case Expr.Binary b when isColumn(b.left()) -> compare(condition, b.left(), b.op(), b.right());
                case Expr.Binary b when isColumn(b.right()) -> compare(condition, b.right(), switch (b.op()) {
                    case "<" -> ">";
                    case "<=" -> ">=";
                    case ">" -> "<";
                    case ">=" -> "<=";
                    default -> b.op();
                }, b.left());
                case Expr.Between b when isColumn(b.expr()) -> {
                    Test low = compare(condition, b.expr(), ">=", b.low());
                    Test high = compare(condition, b.expr(), "<=", b.high());
                    yield low == null || high == null ? null : new Test(condition, low.column, low.kind, b.negated(),
                            Math.max(low.low, high.low), Math.min(low.high, high.high), null);
                }
                default -> null;
            };
        } catch (RuntimeException e) {
            // raised again for the first row that gets to it
            return null;
        }
    }

    private boolean isColumn(Expr expr) {
        return expr instanceof Expr.BoundColumn c && c.slot() >= 0 && c.slot() < columns.size();
    }

    private Test compare(Expr condition, Expr columnRef, String op, Expr constant) {
        boolean isComparison = switch (op) {
            case "=", "!=", "<>", "<", "<=", ">", ">=" -> true;
            default -> false;
        };
        boolean isConstant = constant instanceof Expr.Literal || constant instanceof Expr.Parameter
                || (constant instanceof Expr.BoundColumn c && c.slot() < 0);
        Value v = isComparison && isConstant ? evaluator.eval(constant, null) : Value.NULL;
        if (v.isNull()) {
            return null;
        }
        int slot = ((Expr.BoundColumn) columnRef).slot();
        ColumnDefinition column = columns.get(slot);
        DataType type = column.getType();
        boolean isNegated = op.equals("<>") || op.equals("!=");
        boolean isEquality = isNegated || op.equals("=");
        if (type == DataType.BINARY) {
            boolean isKept = isEquality && v.getType() == type;
            return isKept ? new Test(condition, slot, Kind.TEXT, isNegated, 0, 0, RowCodec.binaryKey(v)) : null;
        }
        if (type == DataType.VARCHAR) {
            // a lone surrogate would become the bytes of another text
            boolean isKept = isEquality && v.getType() == type
                    && new String(v.asString().getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8).equals(v.asString());
            return isKept ? new Test(condition, slot, Kind.TEXT, isNegated, 0, 0, RowCodec.textKey(v.asString())) : null;
        }
        boolean isSameKind = switch (type) {
            case DATE, TIMESTAMP -> v.getType() == DataType.DATE || v.getType() == DataType.TIMESTAMP;
            case INT, BIGINT, DECIMAL ->
                    v.getType() == DataType.INT || v.getType() == DataType.BIGINT || v.getType() == DataType.DECIMAL;
            case DOUBLE -> v.getType() == type || v.getType() == DataType.INT || v.getType() == DataType.BIGINT
                    || (v.getType() == DataType.DECIMAL && Double.isFinite(v.asDouble()));
            default -> v.getType() == type;
        };
        if (!isSameKind) {
            return null;
        }
        Range range = range(isEquality ? "=" : op, v, column);
        Kind kind = switch (type) {
            case DECIMAL -> Kind.DECIMAL;
            case DOUBLE -> Kind.DOUBLE;
            case BOOLEAN -> Kind.BOOLEAN;
            case TIME -> Kind.TIME;
            default -> Kind.NUMBER;
        };
        return new Test(condition, slot, kind, isNegated, range.low, range.high, null);
    }

    private static Range range(String op, Value constant, ColumnDefinition column) {
        // the constant is at floor, or between floor and the next unit
        long floor;
        boolean isExact = true;
        switch (column.getType()) {
            case BOOLEAN -> floor = constant.asBoolean() ? 1 : 0;
            case TIME -> floor = constant.toOrderedLong(0);
            case DOUBLE -> {
                double d = constant.asDouble();
                if (constant.getType() != DataType.DOUBLE) {
                    // the evaluator compares the shortest decimal of each DOUBLE, which grows with the DOUBLE
                    BigDecimal exact = constant.asBigDecimal();
                    while (Double.isFinite(d) && BigDecimal.valueOf(d).compareTo(exact) > 0) {
                        d = Math.nextDown(d);
                    }
                    while (Double.isFinite(Math.nextUp(d)) && BigDecimal.valueOf(Math.nextUp(d)).compareTo(exact) <= 0) {
                        d = Math.nextUp(d);
                    }
                    isExact = Double.isFinite(d) && BigDecimal.valueOf(d).compareTo(exact) == 0;
                }
                floor = ordered(d);
            }
            case DATE -> {
                LocalDateTime at = constant.asLocalDateTime();
                floor = at.toLocalDate().toEpochDay();
                isExact = at.toLocalTime().equals(LocalTime.MIDNIGHT);
            }
            case TIMESTAMP -> {
                LocalDateTime at = constant.asLocalDateTime();
                floor = at.toEpochSecond(ZoneOffset.UTC) * 1_000_000 + at.getNano() / 1000;
                isExact = at.getNano() % 1000 == 0;
            }
            default -> {
                if (constant.getType() != DataType.DECIMAL && column.getType() != DataType.DECIMAL) {
                    floor = constant.asLong();
                    break;
                }
                BigDecimal units = constant.asBigDecimal().movePointRight(column.getType() == DataType.DECIMAL ? column.getScale() : 0);
                BigDecimal whole = units.setScale(0, RoundingMode.FLOOR);
                if (whole.unscaledValue().bitLength() > 63) {
                    return op.equals("=") || op.startsWith("<") != units.signum() > 0 ? Range.NONE : Range.ALL;
                }
                floor = whole.longValue();
                isExact = whole.compareTo(units) == 0;
            }
        }
        return switch (op) {
            case "=" -> isExact ? new Range(floor, floor) : Range.NONE;
            case "<=" -> new Range(Long.MIN_VALUE, floor);
            case "<" -> !isExact ? new Range(Long.MIN_VALUE, floor)
                    : floor == Long.MIN_VALUE ? Range.NONE : new Range(Long.MIN_VALUE, floor - 1);
            default -> isExact && op.equals(">=") ? new Range(floor, Long.MAX_VALUE)
                    : floor == Long.MAX_VALUE ? Range.NONE : new Range(floor + 1, Long.MAX_VALUE);
        };
    }

    /** @return numbers in the order of the comparison of two DOUBLE values: 0.0 equals -0.0, NaN is the greatest */
    private static long ordered(double d) {
        long bits = Double.doubleToLongBits(d + 0.0);
        return bits ^ (bits >> 63 & Long.MAX_VALUE);
    }
}

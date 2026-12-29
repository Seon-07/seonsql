package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FastFilterTest {
    private static final String[] OPERATORS = {"=", "<>", "!=", "<", "<=", ">", ">="};
    private static final LocalDateTime NOON = LocalDateTime.of(2026, 2, 1, 12, 0);

    private final ExprEvaluator evaluator = new ExprEvaluator(null, null, List.of());

    /** @return true or false, or the text of the error */
    private interface Check {
        boolean holds();

        static String outcome(Check check) {
            try {
                return String.valueOf(check.holds());
            } catch (RuntimeException e) {
                return e.toString();
            }
        }
    }

    private static List<Value> edges(DataType type) {
        return switch (type) {
            case INT -> List.of(Value.ofInt(0), Value.ofInt(-1), Value.ofInt(Integer.MAX_VALUE), Value.ofInt(Integer.MIN_VALUE));
            case BIGINT -> List.of(Value.ofBigInt(0), Value.ofBigInt(1), Value.ofBigInt(Long.MAX_VALUE), Value.ofBigInt(Long.MIN_VALUE));
            case DOUBLE -> List.of(Value.ofDouble(0.0), Value.ofDouble(-0.0), Value.ofDouble(Double.NaN), Value.ofDouble(-1.5),
                    Value.ofDouble(Double.NEGATIVE_INFINITY), Value.ofDouble(Double.POSITIVE_INFINITY), Value.ofDouble(Double.MIN_VALUE),
                    Value.ofDouble(Double.longBitsToDouble(0xFFF8000000000001L)));
            case BOOLEAN -> List.of(Value.ofBoolean(true), Value.ofBoolean(false));
            case DATE -> List.of(Value.ofDate(NOON.toLocalDate()), Value.ofDate(NOON.toLocalDate().plusDays(1)), Value.ofDate(LocalDate.EPOCH),
                    Value.ofDate(LocalDate.of(1969, 12, 31)));
            case TIMESTAMP -> List.of(Value.ofTimestamp(NOON), Value.ofTimestamp(NOON.plusNanos(1000)), Value.ofTimestamp(NOON.minusNanos(1000)),
                    Value.ofTimestamp(NOON.toLocalDate().atStartOfDay()), Value.ofTimestamp(LocalDateTime.of(1969, 12, 31, 23, 59, 59, 999_999_000)));
            case DECIMAL -> List.of(Value.ofDecimal(new BigDecimal("1.23")), Value.ofDecimal(new BigDecimal("1.24")),
                    Value.ofDecimal(new BigDecimal("-0.01")), Value.ofDecimal(new BigDecimal("0.00")),
                    Value.ofDecimal(new BigDecimal("123456789012345678901.5")), Value.ofDecimal(new BigDecimal("1.2300")),
                    Value.ofDecimal(BigDecimal.valueOf(Long.MAX_VALUE, 2)), Value.ofDecimal(BigDecimal.valueOf(Long.MIN_VALUE, 2)));
            case VARCHAR -> List.of(Value.ofVarchar(""), Value.ofVarchar("?"), Value.ofVarchar("PAID"), Value.ofVarchar("paid"),
                    Value.ofVarchar("007"), Value.ofVarchar("7"), Value.ofVarchar("\ud55c\uae00"),
                    Value.ofVarchar("0d9f3c1e-5b7a-4c2d-8e6f-001122334455"));
            case TIME -> List.of(Value.ofTime(LocalTime.MIDNIGHT), Value.ofTime(LocalTime.NOON), Value.ofTime(LocalTime.NOON.plusNanos(1000)),
                    Value.ofTime(LocalTime.of(12, 0, 1)), Value.ofTime(LocalTime.MAX));
            case BINARY -> List.of(Value.ofBinary(new byte[0]), Value.ofBinary(new byte[] {0}), Value.ofBinary(new byte[] {-1, 1}),
                    Value.ofBinary("PAID".getBytes(StandardCharsets.UTF_8)), Value.ofBinary(new byte[16]),
                    Value.ofBinary(HexFormat.of().parseHex("0d9f3c1e5b7a4c2d8e6f001122334455")));
        };
    }

    /** Constants next to the edges, between two units of a column, past its range and of other types. */
    private static List<Value> constants() {
        List<Value> constants = new ArrayList<>();
        for (DataType type : DataType.values()) {
            constants.addAll(edges(type));
            constants.add(Value.ofNull(type));
        }
        for (String number : List.of("2147483648", "-2147483649", "9223372036854775808", "-9223372036854775808", "-9223372036854775809",
                "92233720368547758.07", "92233720368547758.071", "-92233720368547758.08", "-92233720368547758.081", "1.234", "1.235", "-0.001",
                "0.5", "-0.5", "-1.5", "1E+3", "1E+900", "-1E+900", "1E-900", "-1E-900", "99999999999999999999.99")) {
            constants.add(Value.ofDecimal(new BigDecimal(number)));
        }
        constants.add(Value.ofTimestamp(NOON.plusNanos(1)));
        constants.add(Value.ofTimestamp(NOON.minusNanos(1)));
        constants.add(Value.ofVarchar("2026-02-01 12:00:00.0000005").asExactTimestamp());
        constants.add(Value.ofVarchar("2026-02-01 00:00:00.0000001").asExactTimestamp());
        constants.add(Value.ofVarchar("1969-12-31 23:59:59.9999999").asExactTimestamp());
        constants.add(Value.ofVarchar("\ud83d"));
        constants.add(Value.ofVarchar("2026-02-01"));
        constants.add(Value.ofVarchar("1.23"));
        constants.add(Value.ofVarchar("12:00"));
        constants.add(Value.ofVarchar("UEFJRA=="));
        return constants;
    }

    private void assertSame(Expr where, List<ColumnDefinition> columns, Value[] row) {
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("t", null, columns);
        byte[] bytes = RowCodec.encode(row, columns);
        RowReader reader = new RowReader(columns);
        reader.row(bytes, 0, bytes.length);
        RowContext decoded = new RowContext(layout, RowCodec.decode(bytes, columns));

        assertEquals(Check.outcome(() -> evaluator.evalBoolean(where, decoded)),
                Check.outcome(() -> new FastFilter(where, columns, layout, evaluator).matches(reader)),
                () -> where + " on " + List.of(decoded.getValues()));
    }

    @ParameterizedTest
    @EnumSource(DataType.class)
    @DisplayName("Every operator with every constant answers and fails as the evaluator does, on either side and in BETWEEN")
    void constantsAtTheEdges(DataType type) {
        List<ColumnDefinition> columns = List.of(RandomRows.column(type, type == DataType.DECIMAL ? 2 : 0));
        Expr column = column(0);
        List<Value> cells = new ArrayList<>(edges(type));
        cells.add(Value.ofNull(type));
        for (Value cell : cells) {
            Value[] row = {cell};
            assertSame(new Expr.IsNull(column, false), columns, row);
            assertSame(new Expr.IsNull(column, true), columns, row);
            for (Value first : constants()) {
                Expr constant = new Expr.Literal(first);
                for (String operator : OPERATORS) {
                    assertSame(new Expr.Binary(operator, column, constant), columns, row);
                    assertSame(new Expr.Binary(operator, constant, column), columns, row);
                }
                for (Value second : constants()) {
                    assertSame(new Expr.Between(column, constant, new Expr.Literal(second), first.isNull() == cell.isNull()), columns, row);
                }
            }
        }
    }

    @Test
    @DisplayName("A DOUBLE column is compared with whole numbers and decimals as the evaluator does, without a Value for the column")
    void doubleAgainstDecimals() {
        List<ColumnDefinition> columns = List.of(RandomRows.column(DataType.DOUBLE, 0));
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("t", null, columns);
        Random random = new Random(29);
        double[] edges = {0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE, Double.MIN_NORMAL, Double.MAX_VALUE, -Double.MAX_VALUE, 1.5, 0.1, 9007199254740992.0,
                9007199254740994.0, 2E23, 1.0E23, Long.MAX_VALUE, Long.MIN_VALUE, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (int i = 0; i < 4000; i++) {
            double d = i < 40 * edges.length ? edges[i % edges.length] : random.nextInt(3) == 0 ? random.nextInt(2000) / 8.0 - 100
                    : Double.longBitsToDouble(random.nextLong());
            double base = Double.isFinite(d) ? d : 0;
            double near = switch (random.nextInt(4)) {
                case 0 -> Math.nextUp(base);
                case 1 -> Math.nextDown(base);
                default -> base;
            };
            BigDecimal decimal = !Double.isFinite(near) ? BigDecimal.ONE : random.nextInt(4) == 0 ? new BigDecimal(near) : BigDecimal.valueOf(near);
            BigDecimal step = decimal.ulp().movePointLeft(random.nextInt(3));
            Value constant = switch (random.nextInt(5)) {
                case 0 -> Value.ofDecimal(decimal.add(step));
                case 1 -> Value.ofDecimal(decimal.subtract(step));
                case 2 -> Value.ofBigInt((long) near);
                case 3 -> Value.ofInt((int) near);
                default -> Value.ofDecimal(decimal);
            };
            Value[] row = {Value.ofDouble(d)};
            for (String operator : OPERATORS) {
                Expr where = new Expr.Binary(operator, column(0), new Expr.Literal(constant));
                assertSame(where, columns, row);
                if (Double.isFinite(constant.asDouble())) {
                    assertEquals(0, new FastFilter(where, columns, layout, evaluator).columnsRead().cardinality(), where::toString);
                }
            }
            assertSame(new Expr.Between(column(0), new Expr.Literal(constant), new Expr.Literal(Value.ofDouble(near)), random.nextBoolean()), columns, row);
        }
    }

    @Test
    @DisplayName("Random AND chains with conditions that fail or stay with the evaluator answer and fail as the evaluator does")
    void randomChains() {
        Random random = new Random(26);
        List<Value> constants = constants();
        int errors = 0;
        int matches = 0;
        for (int i = 0; i < 60_000; i++) {
            List<ColumnDefinition> columns = RandomRows.columns(random, 1 + random.nextInt(6));
            Value[] row = RandomRows.row(random, columns);
            for (int c = 0; c < row.length; c++) {
                List<Value> edges = edges(columns.get(c).getType());
                row[c] = random.nextBoolean() ? row[c] : edges.get(random.nextInt(edges.size()));
            }
            Expr where = null;
            for (int k = random.nextInt(5); k >= 0; k--) {
                int c = random.nextInt(row.length);
                Value near = random.nextInt(4) > 0 ? row[c] : constants.get(random.nextInt(constants.size()));
                Expr constant = new Expr.Literal(near.isNull() && random.nextInt(4) > 0 ? edges(columns.get(c).getType()).get(0) : near);
                String operator = OPERATORS[random.nextInt(OPERATORS.length)];
                Expr failing = SqlParser.parseStandaloneExpression("1 / 0 = 1");
                Expr next = switch (random.nextInt(12)) {
                    case 0 -> failing;
                    case 1 -> new Expr.Binary("OR", new Expr.Binary(operator, column(c), constant), failing);
                    case 2 -> new Expr.Like(column(c), new Expr.Literal(Value.ofVarchar("%0%")), null, random.nextBoolean(), false);
                    case 3 -> new Expr.IsNull(column(c), random.nextBoolean());
                    case 4 -> new Expr.Between(column(c), constant, constant, random.nextBoolean());
                    case 5 -> new Expr.Binary(operator, column(c), column(random.nextInt(row.length)));
                    case 6 -> new Expr.InList(column(c), List.of(constant, new Expr.Literal(Value.NULL)), random.nextBoolean());
                    default -> new Expr.Binary(operator, column(c), constant);
                };
                where = where == null ? next : random.nextInt(5) == 0
                        ? new Expr.Binary("AND", next, where) : new Expr.Binary("AND", where, next);
            }
            assertSame(where, columns, row);
            RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
            layout.addTable("t", null, columns);
            Expr checked = where;
            String outcome = Check.outcome(() -> evaluator.evalBoolean(checked, new RowContext(layout, row)));
            matches += outcome.equals("true") ? 1 : 0;
            errors += outcome.equals("true") || outcome.equals("false") ? 0 : 1;
        }
        assertTrue(errors > 1000 && matches > 1000, errors + " errors, " + matches + " matches");
    }

    @ParameterizedTest
    @DisplayName("Columns that have to become a Value to check the condition")
    @CsvSource(delimiter = ';', value = {
            "a > 5 AND b = '3' AND d BETWEEN '2026-01-01' AND '2026-01-31 12:00:00'; {}",
            "5 < a AND s <> 'x' AND p = TRUE AND m <= 7 AND ts > '2026-01-01' AND s IS NOT NULL; {}",
            "s LIKE 'x%' AND a = 1; {5}",
            "1 / 0 = 1 AND a = 1; {0}",
            "a = 1 AND 1 / 0 = 1 AND b = 1; {1}",
            "a = 1 OR b = 1; {0, 1}",
            "a = b; {0, 1}",
            "s < 'x'; {5}",
            "a = 'x'; {0}"
    })
    void columnsRead(String where, String expected) {
        List<ColumnDefinition> columns = List.of(named("a", DataType.INT, 0), named("b", DataType.BIGINT, 0), named("d", DataType.DATE, 0),
                named("ts", DataType.TIMESTAMP, 0), named("m", DataType.DECIMAL, 2), named("s", DataType.VARCHAR, 0),
                named("p", DataType.BOOLEAN, 0));
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("t", null, columns);
        Expr bound = new ColumnBinder(layout, evaluator).bind(SqlParser.parseStandaloneExpression(where));

        assertEquals(expected, new FastFilter(bound, columns, layout, evaluator).columnsRead().toString());
    }

    private static Expr column(int slot) {
        return new Expr.BoundColumn(new Expr.ColumnRef(null, "c"), slot);
    }

    private static ColumnDefinition named(String name, DataType type, int scale) {
        return new ColumnDefinition(name, type, true, false, false, false, null, 0, scale == 0 ? 0 : 12, scale);
    }
}

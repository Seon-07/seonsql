package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AccumulatorTest {
    private static final List<List<Value>> COLUMNS = List.of(
            ints(1, 2, 2, -7, 0, Integer.MAX_VALUE, Integer.MIN_VALUE),
            bigInts(1, 5, 5, -9, 1L << 53, 1L << 62, Long.MAX_VALUE, Long.MIN_VALUE),
            decimals("1.00", "2.50", "2.50", "-3.75", "0.00", "92233720368547758.07", "-92233720368547758.08"),
            decimals("1.0", "1.00", "3", "0.5", "0.000", "1E+3", "-1E+3", "12345678901234567890.12", "7.123456789012345678"),
            decimals("9E+999", "-9E+999", "1E-900", "5", "0.1"),
            doubles(0.1, 0.2, 2.5, 2.5, -7.25, 1234.5678, 1e-3),
            doubles(0.0, -0.0, 1e300, -1e300, 3e-9, 1.0 / 3, 99999999999.99, 123456789012.3456),
            doubles(1.5, 2.5, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY),
            List.of(Value.ofVarchar("3"), Value.ofVarchar("3.0"), Value.ofVarchar("b"), Value.ofVarchar(""), Value.ofVarchar("10")),
            List.of(Value.ofVarchar("3"), Value.ofVarchar("4"), Value.ofVarchar("2147483647")),
            List.of(Value.ofBoolean(true), Value.ofBoolean(false)),
            List.of(Value.ofDate(LocalDate.of(2024, 1, 2)), Value.ofDate(LocalDate.of(1969, 12, 31)), Value.ofDate(LocalDate.of(2024, 1, 2))));

    private static List<Value> ints(int... values) {
        return Arrays.stream(values).mapToObj(Value::ofInt).toList();
    }

    private static List<Value> bigInts(long... values) {
        return Arrays.stream(values).mapToObj(Value::ofBigInt).toList();
    }

    private static List<Value> decimals(String... values) {
        return Arrays.stream(values).map(s -> Value.ofDecimal(new BigDecimal(s))).toList();
    }

    private static List<Value> doubles(double... values) {
        return Arrays.stream(values).mapToObj(Value::ofDouble).toList();
    }

    /** What the engine did before: collect the values, then compute. */
    private static Value collected(String name, boolean isDistinct, List<Value> values) {
        List<Value> nonNull = values.stream().filter(v -> !v.isNull()).toList();
        Collection<Value> inputs = isDistinct ? new LinkedHashSet<>(nonNull) : nonNull;
        Value acc = null;
        switch (name) {
            case "COUNT" -> {
                return Value.ofBigInt(inputs.size());
            }
            case "SUM" -> {
                for (Value v : inputs) {
                    acc = acc != null ? Value.add(acc, v) : v.getType() == DataType.INT ? Value.ofBigInt(v.asLong()) : v;
                }
            }
            case "AVG" -> {
                BigDecimal sum = BigDecimal.ZERO;
                for (Value v : inputs) {
                    sum = sum.add(v.asBigDecimal());
                }
                acc = inputs.isEmpty() ? null
                        : Value.ofDouble(sum.divide(BigDecimal.valueOf(inputs.size()), 10, RoundingMode.HALF_UP).doubleValue());
            }
            default -> {
                for (Value v : inputs) {
                    if (acc == null || (name.equals("MIN") ? v.compareTo(acc) < 0 : v.compareTo(acc) > 0)) {
                        acc = v;
                    }
                }
            }
        }
        return acc == null ? Value.NULL : acc;
    }

    private static void addPrimitive(Accumulator to, Value v) {
        if (v.isNull()) {
            return;
        }
        switch (v.getType()) {
            case INT -> to.addInt(v.asInt());
            case BIGINT -> to.addLong(v.asLong());
            case DOUBLE -> to.addDouble(v.asDouble());
            case DECIMAL -> {
                BigInteger digits = v.asBigDecimal().unscaledValue();
                if (digits.bitLength() <= 63) {
                    to.addDecimal(digits.longValue(), v.asBigDecimal().scale());
                } else {
                    to.add(v);
                }
            }
            default -> to.add(v);
        }
    }

    private static String shown(Supplier<Value> value) {
        try {
            Value v = value.get();
            return v.getType() + " " + v;
        } catch (SeonSqlException e) {
            return e.getSqlState() + " " + e.getMessage();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"COUNT", "SUM", "AVG", "MIN", "MAX"})
    @DisplayName("하나씩 더한 값, 타입, 자릿수, 오류가 모아서 계산한 것과 같다")
    void sameAsCollecting(String name) {
        Random r = new Random(name.hashCode());
        for (int round = 0; round < 30_000; round++) {
            // now and then two columns together, as CASE and COALESCE can give
            List<Value> from = new ArrayList<>(COLUMNS.get(r.nextInt(COLUMNS.size())));
            if (r.nextInt(5) == 0) {
                from.addAll(COLUMNS.get(r.nextInt(COLUMNS.size())));
            }
            int usable = r.nextInt(3) == 0 ? from.size() : Math.min(from.size(), 5);
            List<Value> values = new ArrayList<>();
            for (int i = r.nextInt(12); i > 0; i--) {
                values.add(r.nextInt(6) == 0 ? Value.NULL : from.get(r.nextInt(usable)));
            }
            boolean isDistinct = r.nextInt(3) == 0;
            Accumulator boxed = Accumulator.of(name, isDistinct);
            Accumulator primitive = Accumulator.of(name, isDistinct);
            Accumulator mixed = Accumulator.of(name, isDistinct);
            for (Value v : values) {
                boxed.add(v);
                addPrimitive(primitive, v);
                if (r.nextBoolean()) {
                    mixed.add(v);
                } else {
                    addPrimitive(mixed, v);
                }
            }
            String expected = shown(() -> collected(name, isDistinct, values));
            String of = name + (isDistinct ? " DISTINCT " : " ") + values;
            assertEquals(expected, shown(boxed::result), of);
            assertEquals(expected, shown(primitive::result), "primitive " + of);
            assertEquals(expected, shown(mixed::result), "mixed " + of);
        }
    }

    @Test
    @DisplayName("AVG 는 자릿수가 다른 DOUBLE 도 십진수로 더한 것과 같다")
    void averageOfDoubles() {
        Random r = new Random(3);
        for (int round = 0; round < 20_000; round++) {
            List<Value> values = new ArrayList<>();
            for (int i = 1 + r.nextInt(5); i > 0; i--) {
                double scale = Math.pow(10, r.nextInt(8));
                values.add(Value.ofDouble(Math.rint(r.nextDouble() * Math.pow(10, r.nextInt(17))) / scale * (r.nextBoolean() ? 1 : -1)));
            }
            Accumulator avg = Accumulator.of("AVG", false);
            values.forEach(v -> avg.addDouble(v.asDouble()));

            assertEquals(shown(() -> collected("AVG", false, values)), shown(avg::result), values.toString());
        }
    }

    @Test
    @DisplayName("SUM 이 BIGINT 를 넘으면 더할 때가 아니라 값을 물을 때 오류가 나고, 다시 줄어도 오류다")
    void overflowIsRaisedWhenAsked() {
        Accumulator sum = Accumulator.of("SUM", false);
        sum.addLong(Long.MAX_VALUE);
        sum.addInt(1);
        sum.addLong(-5);

        assertEquals(SqlState.NUMERIC_OUT_OF_RANGE, assertThrows(SeonSqlException.class, sum::result).getSqlState());
    }

    @Test
    @DisplayName("DECIMAL 의 합이 long 을 여러 번 넘어도 값과 자릿수가 맞다")
    void decimalSumOutgrowsLong() {
        Accumulator sum = Accumulator.of("SUM", false);
        for (int i = 0; i < 1000; i++) {
            sum.addDecimal(Long.MAX_VALUE, 2);
        }
        sum.add(Value.ofDecimal(new BigDecimal("0.125")));

        assertEquals(new BigDecimal(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(1000)), 2).add(new BigDecimal("0.125")),
                sum.result().asBigDecimal());
    }
}

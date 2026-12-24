package com.seon.seonsql.type;

import com.seon.seonsql.exception.SeonSqlException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValueSemanticsTest {

    @Test
    @DisplayName("INT/BIGINT arithmetic overflow is 22003 instead of wrapping around")
    void integerOverflow() {
        assertState("22003", () -> Value.add(Value.ofInt(Integer.MAX_VALUE), Value.ofInt(1)));
        assertState("22003", () -> Value.multiply(Value.ofBigInt(Long.MIN_VALUE), Value.ofInt(-1)));
        assertState("22003", () -> Value.divide(Value.ofInt(Integer.MIN_VALUE), Value.ofInt(-1)));
        assertState("22003", () -> Value.negate(Value.ofInt(Integer.MIN_VALUE)));
        assertEquals(Value.ofBigInt(3_000_000_000L), Value.add(Value.ofBigInt(2_000_000_000L), Value.ofInt(1_000_000_000)));
    }

    @Test
    @DisplayName("division and modulo by zero are 22012 for every numeric type")
    void divisionByZero() {
        assertState("22012", () -> Value.divide(Value.ofInt(1), Value.ofInt(0)));
        assertState("22012", () -> Value.divide(Value.ofDecimal(new BigDecimal("1.0")), Value.ofInt(0)));
        assertState("22012", () -> Value.divide(Value.ofDouble(1.0), Value.ofInt(0)));
        assertState("22012", () -> Value.modulo(Value.ofInt(1), Value.ofBigInt(0)));
        assertState("22012", () -> Value.modulo(Value.ofDouble(1.5), Value.ofDecimal(BigDecimal.ZERO)));
    }

    @Test
    @DisplayName("modulo keeps the fraction for DECIMAL and DOUBLE operands")
    void moduloWithFraction() {
        assertEquals(0, new BigDecimal("1.5").compareTo(Value.modulo(Value.ofDecimal(new BigDecimal("5.5")), Value.ofInt(2)).asBigDecimal()));
        assertEquals(1.5, Value.modulo(Value.ofDouble(5.5), Value.ofInt(2)).asDouble());
        assertEquals(-1.5, Value.modulo(Value.ofDouble(-5.5), Value.ofInt(2)).asDouble());
    }

    @Test
    @DisplayName("INT 1, DECIMAL 1.00 and DOUBLE 1.0 are equal with the same hash")
    void numericEqualityAndHash() {
        Value i = Value.ofInt(1);
        Value d = Value.ofDecimal(new BigDecimal("1.00"));
        Value f = Value.ofDouble(1.0);
        assertEquals(i, d);
        assertEquals(d, f);
        assertEquals(i, f);
        assertEquals(i.hashCode(), d.hashCode());
        assertEquals(i.hashCode(), f.hashCode());
        assertEquals(Value.ofDouble(-0.0), Value.ofInt(0));
        assertEquals(Value.ofDouble(-0.0).hashCode(), Value.ofInt(0).hashCode());
        assertEquals(Value.ofDecimal(new BigDecimal("2.50")).hashCode(), Value.ofDouble(2.5).hashCode());
    }

    @Test
    @DisplayName("BIGINT 2^53+1 and DOUBLE 2^53 are compared exactly")
    void bigintVersusDouble() {
        Value big = Value.ofBigInt((1L << 53) + 1);
        Value dbl = Value.ofDouble((double) (1L << 53));
        assertNotEquals(big, dbl);
        assertEquals(1, big.compareTo(dbl));
    }

    @Test
    @DisplayName("equals across type families is false and never throws")
    void mixedFamilyEquals() {
        assertNotEquals(Value.ofVarchar("abc"), Value.ofInt(1));
        assertNotEquals(Value.ofInt(1), Value.ofVarchar("1"));
        assertNotEquals(Value.ofBoolean(true), Value.ofInt(1));
    }

    @Test
    @DisplayName("integer conversion rounds HALF_UP and rejects out-of-range values with 22003")
    void integerConversion() {
        assertState("22003", () -> Value.ofBigInt(3_000_000_000L).asInt());
        assertState("22003", () -> Value.coerce(Value.ofDouble(Double.NaN), DataType.BIGINT));
        assertState("22003", () -> Value.coerce(Value.ofDecimal(new BigDecimal("1e30")), DataType.BIGINT));
        assertEquals(Value.ofInt(3), Value.coerce(Value.ofDecimal(new BigDecimal("2.5")), DataType.INT));
        assertEquals(Value.ofInt(-3), Value.coerce(Value.ofDouble(-2.5), DataType.INT));
        assertEquals(Value.ofBigInt(3), Value.coerce(Value.ofVarchar(" 2.5 "), DataType.BIGINT));
        assertState("22P02", () -> Value.ofVarchar("abc").asInt());
    }

    private static void assertState(String expected, Executable action) {
        SeonSqlException e = assertThrows(SeonSqlException.class, action);
        assertEquals(expected, e.getSqlState().getCode(), e.getMessage());
    }

    @Test
    @DisplayName("DECIMAL arithmetic, order and hash do not depend on whether the digits fit a long")
    void decimalsAroundTheSizeOfALong() {
        List<BigDecimal> numbers = new ArrayList<>();
        for (BigInteger digits : List.of(BigInteger.ZERO, BigInteger.ONE, BigInteger.TEN, BigInteger.valueOf(1_500_000_000_000_000_000L),
                BigInteger.valueOf(Long.MAX_VALUE), BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE), BigInteger.TEN.pow(30))) {
            for (int scale : new int[]{0, 1, 2, 18, 19, 400}) {
                numbers.add(new BigDecimal(digits, scale));
                numbers.add(new BigDecimal(digits.negate(), scale));
            }
        }
        for (BigDecimal a : numbers) {
            Value x = Value.ofDecimal(a);
            assertEquals(a, x.getRaw());
            assertEquals(a.toString(), x.asString());
            for (BigDecimal b : numbers) {
                Value y = Value.ofDecimal(b);
                assertEquals(a.add(b), Value.add(x, y).getRaw());
                assertEquals(a.subtract(b), Value.subtract(x, y).getRaw());
                assertEquals(a.multiply(b), Value.multiply(x, y).getRaw());
                assertEquals(a.compareTo(b), Integer.signum(x.compareTo(y)), a + " and " + b);
                assertTrue(a.compareTo(b) != 0 || x.hashCode() == y.hashCode(), a + " and " + b);
            }
            for (long n : new long[]{0, 1, -1, Long.MAX_VALUE, Long.MIN_VALUE}) {
                assertEquals(a.compareTo(BigDecimal.valueOf(n)), Integer.signum(x.compareTo(Value.ofBigInt(n))), a + " and " + n);
                assertEquals(BigDecimal.valueOf(n).multiply(a), Value.multiply(Value.ofBigInt(n), x).getRaw());
            }
        }
    }
}

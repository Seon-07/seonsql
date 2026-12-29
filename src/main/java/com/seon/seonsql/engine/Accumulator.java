package com.seon.seonsql.engine;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.Set;

/** Running state of one aggregate function over the rows of one group. */
abstract sealed class Accumulator {
    /** First error of the function itself. */
    private RuntimeException failure;

    /** @param name an aggregate function other than LISTAGG; without COUNT(*), which needs no argument */
    static Accumulator of(String name, boolean isDistinct) {
        Accumulator plain = switch (name) {
            case "COUNT" -> new Count();
            case "SUM" -> new Sum();
            case "AVG" -> new Avg();
            case "MIN" -> new Extreme(false);
            case "MAX" -> new Extreme(true);
            case "STDDEV", "STDDEV_SAMP" -> new Variance(true, true);
            case "STDDEV_POP" -> new Variance(false, true);
            case "VARIANCE", "VAR_SAMP" -> new Variance(true, false);
            case "VAR_POP" -> new Variance(false, false);
            case "EVERY", "BOOL_AND" -> new Truth(false);
            case "ANY", "SOME", "BOOL_OR" -> new Truth(true);
            default -> throw new IllegalArgumentException("Unknown aggregate: " + name);
        };
        return isDistinct ? new Distinct(plain) : plain;
    }

    /** Skips NULL. An error, such as a SUM out of range, is thrown by result and not here. */
    final void add(Value v) {
        if (failure != null || v.isNull()) {
            return;
        }
        try {
            accept(v);
        } catch (RuntimeException e) {
            failure = e;
        }
    }

    /** Same as add of an INT. */
    void addInt(int v) {
        add(Value.ofInt(v));
    }

    /** Same as add of a BIGINT. */
    void addLong(long v) {
        add(Value.ofBigInt(v));
    }

    /** Same as add of the DECIMAL unscaled * 10^-scale. */
    void addDecimal(long unscaled, int scale) {
        add(Value.ofDecimal(BigDecimal.valueOf(unscaled, scale)));
    }

    /** Same as add of a DOUBLE. */
    void addDouble(double v) {
        add(Value.ofDouble(v));
    }

    /** @throws RuntimeException the first error of the function */
    final Value result() {
        if (failure != null) {
            throw failure;
        }
        return total();
    }

    abstract void accept(Value v);

    abstract Value total();

    private static boolean isOverflow(long a, long b, long sum) {
        return ((a ^ sum) & (b ^ sum)) < 0;
    }

    private static final class Count extends Accumulator {
        private long count;

        @Override
        void addInt(int v) {
            count++;
        }

        @Override
        void addLong(long v) {
            count++;
        }

        @Override
        void addDecimal(long unscaled, int scale) {
            count++;
        }

        @Override
        void addDouble(double v) {
            count++;
        }

        @Override
        void accept(Value v) {
            count++;
        }

        @Override
        Value total() {
            return Value.ofBigInt(count);
        }
    }

    /** Gives what adding with Value.add from the first value on gives. */
    private static final class Sum extends Accumulator {
        /** BIGINT, DECIMAL or DOUBLE while the sum runs in the fields below, else null. */
        private DataType running;
        private int scale;
        private long digits;
        private double real;
        /** The sum when it does not run, and beside a running DECIMAL the part that outgrew a long. */
        private Value boxed;

        @Override
        void addInt(int v) {
            if (!addIntegral(v)) {
                super.addInt(v);
            }
        }

        @Override
        void addLong(long v) {
            if (!addIntegral(v)) {
                super.addLong(v);
            }
        }

        @Override
        void addDecimal(long unscaled, int scale) {
            if (running == null && boxed == null && scale >= 0 && scale <= Value.MAX_DECIMAL_EXPONENT) {
                running = DataType.DECIMAL;
                this.scale = scale;
                digits = unscaled;
            } else if (running == DataType.DECIMAL && this.scale == scale) {
                long sum = digits + unscaled;
                if (isOverflow(digits, unscaled, sum)) {
                    // sums of longs stay far from the largest DECIMAL, so adding late misses no error
                    boxed = total();
                    sum = unscaled;
                }
                digits = sum;
            } else {
                super.addDecimal(unscaled, scale);
            }
        }

        @Override
        void addDouble(double v) {
            if (!addReal(v)) {
                super.addDouble(v);
            }
        }

        private boolean addIntegral(long v) {
            if (running == null && boxed == null) {
                running = DataType.BIGINT;
                digits = v;
                return true;
            }
            long sum = digits + v;
            if (running != DataType.BIGINT || isOverflow(digits, v, sum)) {
                return false;
            }
            digits = sum;
            return true;
        }

        private boolean addReal(double v) {
            if (running == null && boxed == null) {
                running = DataType.DOUBLE;
                real = v;
                return true;
            }
            if (running != DataType.DOUBLE) {
                return false;
            }
            real += v;
            return true;
        }

        @Override
        void accept(Value v) {
            boolean isAdded = switch (v.getType()) {
                case INT, BIGINT -> addIntegral(v.asLong());
                case DOUBLE -> addReal(v.asDouble());
                default -> false;
            };
            if (!isAdded) {
                Value sum = total();
                boxed = sum.isNull() ? v : Value.add(sum, v);
                running = null;
            }
        }

        @Override
        Value total() {
            if (running == null) {
                return boxed == null ? Value.NULL : boxed;
            }
            return switch (running) {
                case BIGINT -> Value.ofBigInt(digits);
                case DOUBLE -> Value.ofDouble(real);
                default -> {
                    Value part = Value.ofDecimal(BigDecimal.valueOf(digits, scale));
                    yield boxed == null ? part : Value.add(boxed, part);
                }
            };
        }
    }

    private static final class Avg extends Accumulator {
        /** Decimal places at which most DOUBLE values are a whole number of steps. */
        private static final int DOUBLE_SCALE = 4;
        private static final double DOUBLE_STEPS = 1e4;

        private long count;
        /** Part of the sum that is not in big yet, at scale. */
        private long digits;
        private int scale;
        private BigDecimal big = BigDecimal.ZERO;

        @Override
        void addInt(int v) {
            addDecimal(v, 0);
        }

        @Override
        void addLong(long v) {
            addDecimal(v, 0);
        }

        @Override
        void addDecimal(long unscaled, int scale) {
            long sum = digits + unscaled;
            if (this.scale != scale || isOverflow(digits, unscaled, sum)) {
                big = big.add(BigDecimal.valueOf(digits, this.scale));
                this.scale = scale;
                sum = unscaled;
            }
            digits = sum;
            count++;
        }

        @Override
        void addDouble(double v) {
            if (!addShort(v)) {
                super.addDouble(v);
            }
        }

        /**
         * @return false when v may have more digits than this takes
         * @implNote no two decimals of up to 15 digits are the same DOUBLE, so BigDecimal.valueOf gives this one too
         */
        private boolean addShort(double v) {
            double steps = Math.rint(v * DOUBLE_STEPS);
            if (!(Math.abs(steps) < 1e15) || steps / DOUBLE_STEPS != v) {
                return false;
            }
            addDecimal((long) steps, DOUBLE_SCALE);
            return true;
        }

        @Override
        void accept(Value v) {
            switch (v.getType()) {
                case INT, BIGINT -> addDecimal(v.asLong(), 0);
                case DOUBLE -> {
                    if (!addShort(v.asDouble())) {
                        addBig(v);
                    }
                }
                default -> addBig(v);
            }
        }

        private void addBig(Value v) {
            big = big.add(v.asBigDecimal());
            count++;
        }

        @Override
        Value total() {
            if (count == 0) {
                return Value.NULL;
            }
            BigDecimal sum = big.add(BigDecimal.valueOf(digits, scale));
            return Value.ofDouble(sum.divide(BigDecimal.valueOf(count), 10, RoundingMode.HALF_UP).doubleValue());
        }
    }

    /** Keeps the first of equal values: 1.0 and 1.00 are equal but look different. */
    private static final class Extreme extends Accumulator {
        private static final int NO_SCALE = Integer.MIN_VALUE;

        private final boolean isMax;
        private Value best;
        /** Digits and scale of best when it came from addDecimal, else NO_SCALE. */
        private long digits;
        private int scale = NO_SCALE;

        private Extreme(boolean isMax) {
            this.isMax = isMax;
        }

        private boolean isBetter(int order) {
            return isMax ? order > 0 : order < 0;
        }

        @Override
        void addInt(int v) {
            if (best == null || best.getType() != DataType.INT || isBetter(Long.compare(v, best.asLong()))) {
                super.addInt(v);
            }
        }

        @Override
        void addLong(long v) {
            if (best == null || best.getType() != DataType.BIGINT || isBetter(Long.compare(v, best.asLong()))) {
                super.addLong(v);
            }
        }

        @Override
        void addDecimal(long unscaled, int scale) {
            if (this.scale == scale && !isBetter(Long.compare(unscaled, digits))) {
                return;
            }
            Value before = best;
            super.addDecimal(unscaled, scale);
            if (best != before) {
                digits = unscaled;
                this.scale = scale;
            }
        }

        @Override
        void addDouble(double v) {
            if (best != null && best.getType() == DataType.DOUBLE) {
                double known = best.asDouble();
                if (v == known || !isBetter(Double.compare(v, known))) {
                    return;
                }
            }
            super.addDouble(v);
        }

        @Override
        void accept(Value v) {
            if (best == null || isBetter(v.compareTo(best))) {
                best = v;
                scale = NO_SCALE;
            }
        }

        @Override
        Value total() {
            return best == null ? Value.NULL : best;
        }
    }

    /** Welford's method: the mean and the sum of squared distances from it are corrected by every value. */
    private static final class Variance extends Accumulator {
        private final boolean isSample;
        private final boolean isRoot;
        private long count;
        private double mean;
        private double squares;

        private Variance(boolean isSample, boolean isRoot) {
            this.isSample = isSample;
            this.isRoot = isRoot;
        }

        @Override
        void accept(Value v) {
            double x = v.asDouble();
            double distance = x - mean;
            mean += distance / ++count;
            squares += distance * (x - mean);
        }

        @Override
        Value total() {
            long divisor = isSample ? count - 1 : count;
            if (divisor < 1) {
                return Value.NULL;
            }
            return Value.ofDouble(isRoot ? Math.sqrt(squares / divisor) : squares / divisor);
        }
    }

    /** BOOL_OR, which one TRUE decides, or BOOL_AND, which one FALSE decides. */
    private static final class Truth extends Accumulator {
        private final boolean deciding;
        private Value result = Value.NULL;

        private Truth(boolean deciding) {
            this.deciding = deciding;
        }

        @Override
        void accept(Value v) {
            if (result.isNull() || v.asBoolean() == deciding) {
                result = Value.ofBoolean(v.asBoolean());
            }
        }

        @Override
        Value total() {
            return result;
        }
    }

    /** Passes on the first of equal values. */
    private static final class Distinct extends Accumulator {
        private final Accumulator plain;
        /** Set aside until a second value comes, because many groups have only one. */
        private Value first;
        private Set<Value> seen;

        private Distinct(Accumulator plain) {
            this.plain = plain;
        }

        @Override
        void accept(Value v) {
            if (first == null) {
                first = v;
            } else {
                if (seen == null && !first.equals(v)) {
                    seen = new HashSet<>(4);
                    seen.add(first);
                }
                if (seen == null || !seen.add(v)) {
                    return;
                }
            }
            plain.add(v);
        }

        @Override
        Value total() {
            return plain.result();
        }
    }
}

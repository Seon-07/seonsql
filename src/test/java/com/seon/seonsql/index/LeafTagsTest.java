package com.seon.seonsql.index;

import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LeafTagsTest {
    @Test
    @DisplayName("어떤 키로 정한 구별값이든 순서가 compareTo 와 어긋나지 않고, 같은 키는 구별값이 같다")
    void tagsNeverContradictCompareTo() {
        long decided = 0;
        int withNext = 0;
        for (int seed = 0; seed < 12_000; seed++) {
            Random random = new Random(seed);
            RandomKeys keys = seed % 2 == 0 ? new RandomKeys(random, 1 + random.nextInt(3), random.nextInt(3) * 10)
                    : RandomKeys.withFewLeadingValues(random, 2 + random.nextInt(2), random.nextInt(3) * 10);
            LeafTags.Fit fit = LeafTags.choose(sorted(keys, 1 + random.nextInt(130)), null);
            withNext += hasNext(fit.tags()) ? 1 : 0;
            if (random.nextInt(3) == 0) {
                fit = LeafTags.choose(sorted(keys, 1 + random.nextInt(130)), fit.tags());
            }
            LeafTags tags = fit.tags();
            if (random.nextInt(3) == 0) {
                tags = random.nextInt(4) == 0 ? tags.withoutOrder() : tags.startingAt(keys.key(false));
            }
            for (int i = 0; i < 120; i++) {
                decided += check(tags, fit.base(), fit.shift(), keys.key(false), keys.key(i % 2 == 0), seed + " " + keys);
            }
        }
        assertTrue(decided > 10_000, decided + " pairs were equal by their tags alone");
        assertTrue(withNext > 1500, "precondition: " + withNext + " tags tell the next column too");
    }

    @Test
    @DisplayName("A shorter prefix turns the orders it had into those it would have given itself")
    void shorterPrefix() {
        int shortened = 0;
        for (int seed = 0; seed < 4000; seed++) {
            // given
            Random random = new Random(seed);
            String start = "ORD-2026-00af".substring(0, random.nextInt(14)) + "0".repeat(random.nextInt(20));
            IndexKey[] sample = new IndexKey[20];
            for (int i = 0; i < sample.length; i++) {
                sample[i] = new IndexKey(Value.ofVarchar(start + text(random)));
            }
            Arrays.sort(sample);
            LeafTags tags = LeafTags.choose(sample, null).tags();
            if (tags.rankOf(sample[0]) != LeafTags.ORDERED) {
                continue;
            }

            // when
            IndexKey other = new IndexKey(Value.ofVarchar(start.substring(0, random.nextInt(start.length() + 1)) + text(random)));
            LeafTags wider = tags.reaching(other);

            // then
            shortened += wider == tags ? 0 : 1;
            for (IndexKey key : sample) {
                assertEquals(wider.orderOf(key), wider.orderFrom(tags, tags.orderOf(key)), seed + ": " + key + " beside " + other);
                int cmp = Long.compare(wider.orderOf(key), wider.orderOf(other));
                assertTrue(cmp == 0 || cmp == Integer.signum(key.compareTo(other)), seed + ": " + key + " beside " + other);
            }
        }
        assertTrue(shortened > 1000, "precondition: many prefixes are shortened, not " + shortened);
    }

    private static String text(Random random) {
        String letters = random.nextInt(3) > 0 ? "0123456789abcdef" : "09af AF-z\0\u00ff\u0100\uac00";
        return random.ints(random.nextInt(9), 0, letters.length()).mapToObj(i -> letters.substring(i, i + 1)).collect(Collectors.joining());
    }

    /** @return 1 when equal tags were enough to know that the keys are equal */
    private static int check(LeafTags tags, long base, int shift, IndexKey row, IndexKey other, String message) {
        int cmp = row.compareTo(other);
        int tag = tags.tagOf(row, base, shift);
        int otherTag = tags.tagOf(other, base, shift);
        assertTrue(tag >= LeafTags.BELOW && tag <= LeafTags.ABOVE && otherTag >= LeafTags.BELOW, message);
        String pair = message + ": " + row + " has " + tag + ", " + other + " has " + otherTag;
        if (tag != otherTag) {
            assertEquals(Integer.compare(tag, otherTag), Integer.signum(cmp), pair);
        }
        int width = row.getValues().length;
        for (int length = 1; length < width; length++) {
            IndexKey start = new IndexKey(Arrays.copyOf(other.getValues(), length));
            int lowest = tags.tagOf(start, base, shift);
            int highest = tags.tagOf(start, base, shift, true);
            int startCmp = Integer.signum(row.comparePrefix(start));
            if (lowest == LeafTags.LEADING) {
                assertTrue(tag == LeafTags.BELOW || tag == LeafTags.ABOVE || startCmp == 0, pair);
            } else if (lowest >= 0) {
                String part = pair + ", " + start + " has " + lowest + " to " + highest;
                assertTrue(lowest <= highest && (lowest == highest || tags.isPartial(length)), part);
                if (tag < lowest || tag > highest) {
                    assertEquals(tag < lowest ? -1 : 1, startCmp, part);
                } else if (tag > lowest && tag < highest || lowest == highest && tags.isDecisive(length, tag, base, shift)
                        || tags.isPartial(length) && tags.isWhole(start, base, shift) && tag >= LeafTags.ORDERED && tag < LeafTags.ABOVE) {
                    assertEquals(0, startCmp, part);
                }
            }
        }
        if (tag == otherTag && tags.isDecisive(width, tag, base, shift)) {
            assertEquals(0, cmp, pair);
            return 1;
        }
        return 0;
    }

    @Test
    @DisplayName("표기만 다른 같은 값은 구별값이 같고, 마이크로초보다 잔 상수와 UTF-16 순서도 지킨다")
    void equalInOtherSpellings() {
        assertSameTag(Value.ofDecimal(new BigDecimal("1.0")), Value.ofDecimal(new BigDecimal("1.00")));
        assertSameTag(Value.ofDecimal(new BigDecimal("1E+2")), Value.ofDecimal(new BigDecimal("100.000")));
        assertSameTag(Value.ofDouble(0.0), Value.ofDouble(-0.0));
        assertSameTag(Value.ofDouble(Double.NaN), Value.ofDouble(Double.longBitsToDouble(0xfff8000000000001L)));
        assertSameTag(Value.ofInt(7), Value.ofBigInt(7));

        Value micro = Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0, 0, 1000));
        Value nano = Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0, 0, 1001));
        LeafTags.Fit one = LeafTags.choose(new IndexKey[] {new IndexKey(micro)}, null);
        int tag = one.tags().tagOf(new IndexKey(nano), one.base(), one.shift());
        assertEquals(one.values()[0], tag);
        assertEquals(false, one.tags().isDecisive(1, tag, one.base(), one.shift()));

        // an emoji is above U+E000 in UTF-8 but below it here
        IndexKey[] texts = {new IndexKey(Value.ofVarchar("\ud83d\ude00")), new IndexKey(Value.ofVarchar("\ue000"))};
        LeafTags.Fit fit = LeafTags.choose(texts, null);
        assertTrue(fit.values()[0] < fit.values()[1]);
    }

    @Test
    @DisplayName("한 잎에 모이는 흔한 키들은 서로 다른 구별값을 받는다")
    void usualKeysGetDifferentTags() {
        IndexKey[][] leaves = new IndexKey[8][128];
        for (int i = 0; i < 128; i++) {
            leaves[0][i] = new IndexKey(Value.ofBigInt(3_000_000_000L + i));
            leaves[1][i] = new IndexKey(Value.ofVarchar("ORD-20260101-" + String.format("%08d", 12_345 + i)));
            leaves[2][i] = new IndexKey(Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(24L * i)));
            leaves[3][i] = new IndexKey(Value.ofVarchar("PAID"), Value.ofDate(LocalDate.of(2026, 1, 1).plusDays(i)));
            leaves[4][i] = new IndexKey(Value.ofVarchar(String.valueOf((char) ('\uac00' + 7 * i)) + "\uc528"));
            leaves[5][i] = new IndexKey(Value.ofDecimal(BigDecimal.valueOf(1999 + i, 2)));
            leaves[6][i] = new IndexKey(Value.ofTime(LocalTime.of(9, 0).plusMinutes(5L * i)));
            leaves[7][i] = new IndexKey(Value.ofBinary(ByteBuffer.allocate(16).putLong(0x0190A1B2_C3D47000L + ((long) i << 16)).array()));
        }
        for (IndexKey[] keys : leaves) {
            LeafTags.Fit fit = LeafTags.choose(keys, null);
            assertEquals(128, fit.settled(), keys[0].toString());
            assertNotEquals(LeafTags.ABOVE, (int) fit.values()[127]);
        }
    }

    @Test
    @DisplayName("A few leading values leave room to tell the next column apart, whether they are numbers in a row, far apart, or texts")
    void fewLeadingValuesTellTheNextColumn() {
        for (int perValue : new int[] {5, 20, 50, 100}) {
            IndexKey[][] leaves = new IndexKey[6][128];
            for (int i = 0; i < 128; i++) {
                int group = (i + 7) / perValue;
                Value at = Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds((i + 7) % perValue * 3600L + i * 7L % 50));
                leaves[0][i] = new IndexKey(Value.ofBigInt(70_000 + group), at);
                leaves[1][i] = new IndexKey(Value.ofInt(-20 + 3 * group), at);
                leaves[2][i] = new IndexKey(Value.ofBigInt(5_000), Value.ofInt(group), Value.ofVarchar("line " + (100 + (i + 7) % perValue)));
                leaves[3][i] = new IndexKey(Value.ofInt(group / 2), Value.ofInt(group % 2), at);
                leaves[4][i] = new IndexKey(Value.ofBigInt(group * 0x123456789ABCDEL), at);
                leaves[5][i] = new IndexKey(Value.ofVarchar(new UUID(group * 0x1234567800000000L, 0).toString()), at);
            }
            for (int k = 0; k < (perValue < 20 ? 4 : 6); k++) {
                LeafTags.Fit fit = LeafTags.choose(leaves[k], null);
                assertTrue(fit.settled() > 115, perValue + " per value, " + leaves[k][0] + ": only " + fit.settled() + " told apart");
            }
        }

        // line numbers of orders: equal tags are equal keys
        IndexKey[] lines = new IndexKey[128];
        Arrays.setAll(lines, i -> new IndexKey(Value.ofBigInt(900 + i / 4), Value.ofInt(1 + i % 4)));
        LeafTags.Fit fit = LeafTags.choose(lines, null);
        assertEquals(128, fit.settled());
        assertEquals(0, fit.shift());
        assertTrue(fit.tags().isDecisive(2, fit.values()[50], fit.base(), fit.shift()));
        assertFalse(fit.tags().isDecisive(1, fit.values()[50], fit.base(), fit.shift()));
    }

    @Test
    @DisplayName("Tags that a loader widens key by key keep the order of all keys and turn older orders into their own")
    void widerTags() {
        int widened = 0;
        int dropped = 0;
        for (int seed = 0; seed < 3000; seed++) {
            // given
            Random random = new Random(seed);
            RandomKeys any = new RandomKeys(random, 2, random.nextInt(2) * 10);
            long step = 1L << random.nextInt(40);
            IndexKey[] keys = new IndexKey[60];
            for (int i = 0; i < keys.length; i++) {
                long next = random.nextInt(4) == 0 ? -step * i : step * i + random.nextInt(9);
                Value first = random.nextInt(400) == 0 ? Value.ofBigInt(random.nextLong()) : Value.ofBigInt(random.nextInt(4) - 1);
                Value second = random.nextInt(300) == 0 ? Value.ofBigInt(random.nextBoolean() ? Long.MIN_VALUE : Long.MAX_VALUE) : Value.ofBigInt(next);
                if (random.nextInt(60) == 0) {
                    // far from all others, as a date long ago
                    second = Value.ofBigInt((random.nextInt(4) == 0 ? 1L : -1L) << random.nextInt(63));
                }
                keys[i] = seed % 4 == 0 ? any.key(false) : new IndexKey(first, random.nextInt(20) == 0 ? Value.NULL : second);
            }
            IndexKey[] sample = Arrays.copyOf(keys, 20);
            Arrays.sort(sample);
            LeafTags tags = LeafTags.forSample(sample);
            boolean hadNext = hasNext(tags);

            // when
            long[] orders = new long[keys.length];
            for (int i = 0; i < keys.length; i++) {
                if (tags.rankOf(keys[i]) == LeafTags.ORDERED) {
                    LeafTags wider = tags.reaching(keys[i]);
                    for (int k = 0; wider != tags && k < i; k++) {
                        orders[k] = tags.rankOf(keys[k]) == LeafTags.ORDERED ? wider.orderFrom(tags, orders[k]) : 0;
                    }
                    widened += hadNext && wider != tags ? 1 : 0;
                    tags = wider;
                    orders[i] = tags.orderOf(keys[i]);
                }
            }
            dropped += hadNext && !hasNext(tags) ? 1 : 0;

            // then
            for (int i = 0; i < keys.length; i++) {
                if (tags.rankOf(keys[i]) != LeafTags.ORDERED) {
                    continue;
                }
                assertEquals(tags.orderOf(keys[i]), orders[i], seed + ": " + keys[i]);
                for (int k = 0; k < i; k++) {
                    int cmp = tags.rankOf(keys[k]) == LeafTags.ORDERED ? Long.compare(orders[k], orders[i]) : 0;
                    assertTrue(cmp == 0 || cmp == Integer.signum(keys[k].compareTo(keys[i])), seed + ": " + keys[k] + " beside " + keys[i]);
                }
            }
        }
        assertTrue(widened > 500 && dropped > 50, "precondition: " + widened + " times wider, " + dropped + " times without the next column");
    }

    static boolean hasNext(LeafTags tags) {
        try {
            Field next = LeafTags.class.getDeclaredField("next");
            next.setAccessible(true);
            return next.get(tags) != null;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertSameTag(Value a, Value b) {
        for (Value chosenFrom : List.of(a, b)) {
            LeafTags.Fit fit = LeafTags.choose(new IndexKey[] {new IndexKey(chosenFrom)}, null);
            assertEquals(fit.tags().tagOf(new IndexKey(a), fit.base(), fit.shift()),
                    fit.tags().tagOf(new IndexKey(b), fit.base(), fit.shift()), a + " and " + b);
        }
    }

    private static IndexKey[] sorted(RandomKeys keys, int count) {
        IndexKey[] sorted = new IndexKey[count];
        Arrays.setAll(sorted, i -> keys.key(false));
        Arrays.sort(sorted);
        return sorted;
    }
}

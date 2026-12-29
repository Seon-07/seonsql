package com.seon.seonsql.wal;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalFormatTest {
    private static final int HEADER_SIZE = 12;

    @TempDir
    private Path dir;
    private Path file;

    @BeforeEach
    void setUp() {
        file = dir.resolve("db.wal");
    }

    @AfterEach
    void tearDown() {
        WalManager.clearFaultForTest();
    }

    @Test
    @DisplayName("every record comes back with its type, ids, slot and payload, also when a reopened log is continued")
    void roundTrip() {
        // given
        long[] txIds = {0, 1, 127, 128, Long.MAX_VALUE};
        int[] pageIds = {-1, 0, 126, 127, 16_383, Integer.MAX_VALUE};
        int[] payloadSizes = {0, 1, 110, 130, 4096, 20_000};
        List<String> expected = new ArrayList<>();

        // when
        int i = 0;
        for (WalRecordType type : WalRecordType.values()) {
            for (int round = 0; round < 6; round++, i++) {
                long txId = txIds[i % txIds.length];
                int pageId = pageIds[(i + round) % pageIds.length];
                int slotId = type.hasSlot() ? round * 700 : -1;
                byte[] payload = payload(i, payloadSizes[(i / 2) % payloadSizes.length]);
                if (type == WalRecordType.CHECKPOINT) {
                    continue;
                }
                // each one continues a log nobody has read since it was opened
                try (WalManager wal = new WalManager(file)) {
                    wal.append(txId, type, pageId, slotId, payload, false);
                }
                expected.add(text(new WalRecord(txId, type, pageId, slotId, payload)));
            }
        }

        // then
        assertEquals(expected, read(file));
    }

    @Test
    @DisplayName("a commit takes 8 bytes, a row 9 more than its own bytes, and only the first record carries the header")
    void sizes() throws IOException {
        try (WalManager wal = new WalManager(file)) {
            assertEquals(HEADER_SIZE + 9 + 20, wal.append(5, WalRecordType.ROW_INSERT, 3, 7, new byte[20], false));
            assertEquals(HEADER_SIZE + 9 + 20 + 8, wal.append(5, WalRecordType.COMMIT, -1, null, false));
            assertEquals(wal.size(), Files.size(file));

            wal.truncate();
            assertEquals(0, wal.size());
            assertEquals(0, Files.size(file));

            assertEquals(HEADER_SIZE + 8, wal.append(5, WalRecordType.COMMIT, -1, null, false));
        }
    }

    @Test
    @DisplayName("a log cut off at any byte gives its whole records only, and a record appended then is read after them")
    void cutAtEveryByte() throws IOException {
        // given
        List<Long> ends = new ArrayList<>();
        List<String> records = writeLog(file, 1, ends);
        byte[] log = Files.readAllBytes(file);
        Path cut = dir.resolve("cut.wal");

        for (int length = 0; length <= log.length; length++) {
            Files.write(cut, Arrays.copyOf(log, length));
            List<String> expected = new ArrayList<>(records.subList(0, countUpTo(ends, length)));

            // when
            List<String> found;
            try (WalManager wal = new WalManager(cut)) {
                found = texts(wal.readRecordsSinceLastCheckpoint());
                assertArrayEquals(Arrays.copyOf(log, length), Files.readAllBytes(cut), "reading changed the file");
                wal.append(9, WalRecordType.ROW_DELETE, 4, 2, new byte[]{42}, false);
            }

            // then
            assertEquals(expected, found, "cut at " + length);
            expected.add(text(new WalRecord(9, WalRecordType.ROW_DELETE, 4, 2, new byte[]{42})));
            assertEquals(expected, read(cut), "appended after the cut at " + length);
        }
    }

    @Test
    @DisplayName("one flipped bit ends the log before the record that holds it; in the magic or format it rejects the file, except from 5 to 4")
    void flipEveryBit() throws IOException {
        // given
        List<Long> ends = new ArrayList<>();
        List<String> records = writeLog(file, 1, ends);
        byte[] log = Files.readAllBytes(file);
        Path damaged = dir.resolve("damaged.wal");

        for (int bit = 0; bit < log.length * 8; bit++) {
            byte[] bytes = log.clone();
            bytes[bit / 8] ^= (byte) (1 << (bit % 8));
            Files.write(damaged, bytes);

            // when, then
            if (bit == 7 * 8) {
                assertEquals(records, read(damaged), "format 4 has the same records");
            } else if (bit / 8 < 8) {
                assertRejected(damaged, bytes);
            } else {
                assertEquals(records.subList(0, countUpTo(ends, bit / 8)), read(damaged), "bit " + bit);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    @DisplayName("records of the log before it was emptied are not read, even when they start right behind the new ones")
    void staleRecordsBehindNewOnes(long txId) throws IOException {
        // given
        List<Long> ends = new ArrayList<>();
        List<String> records = writeLog(file, 1, ends);
        byte[] old = Files.readAllBytes(file);

        for (int kept = 1; kept < records.size(); kept++) {
            // when
            List<Long> newEnds = new ArrayList<>();
            List<String> newRecords = writeLog(file, txId, newEnds);
            byte[] log = Files.readAllBytes(file);
            assertEquals(ends, newEnds, "precondition: the old records start where the new ones end");
            int end = Math.toIntExact(ends.get(kept - 1));
            System.arraycopy(old, end, log, end, old.length - end);
            Files.write(file, log);

            // then
            assertEquals(newRecords.subList(0, kept), read(file));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 11, 12, 5000})
    @DisplayName("a file shorter than the header or with only zeros in its place is an empty log that can be written")
    void unfinishedHeaderIsEmptyLog(int zeros) throws IOException {
        Files.write(file, new byte[zeros]);
        try (WalManager wal = new WalManager(file)) {
            assertEquals(0, wal.size());
            assertEquals(List.of(), wal.readRecordsSinceLastCheckpoint());
            wal.append(1, WalRecordType.COMMIT, -1, null, true);
        }
        assertEquals(List.of("1 COMMIT -1 -1 []"), read(file));
    }

    @Test
    @DisplayName("a log of an older or a later format, or another file is rejected and not changed")
    void rejectsOtherFiles() throws IOException {
        byte[] before = ByteBuffer.allocate(4 + 21 + 8).putInt(21).putLong(1).putLong(1).put((byte) 1).putInt(-1).putLong(77).array();
        writeLog(file, 1, new ArrayList<>());
        byte[] format3 = ByteBuffer.wrap(Files.readAllBytes(file)).putInt(4, 3).array();
        byte[] later = ByteBuffer.wrap(Files.readAllBytes(file)).putInt(4, 6).array();
        for (byte[] other : List.of(before, format3, later, "This is some other file".getBytes())) {
            Files.write(file, other);
            assertRejected(file, other);
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 2, 1 << 20, 1 << 30, Integer.MAX_VALUE, 1L << 40, Long.MAX_VALUE, -1})
    @DisplayName("a damaged length neither asks for memory nor hides the records before it")
    void damagedLength(long length) throws IOException {
        // given
        List<String> records = writeLog(file, 1, new ArrayList<>());
        ByteBuffer log = ByteBuffer.allocate(1000).put(Files.readAllBytes(file));
        long rest = length;
        while (rest >>> 7 != 0) {
            log.put((byte) (rest | 0x80));
            rest >>>= 7;
        }
        log.put((byte) rest);
        Files.write(file, log.array());

        // when, then
        assertEquals(records, read(file));
    }

    @Test
    @DisplayName("records before the last checkpoint are left out, and the log can be continued after a checkpoint")
    void readsSinceLastCheckpoint() {
        writeLog(file, 1, new ArrayList<>());
        try (WalManager wal = new WalManager(file)) {
            wal.append(0, WalRecordType.CHECKPOINT, -1, null, false);
        }
        assertEquals(List.of(), read(file));
        try (WalManager wal = new WalManager(file)) {
            wal.readRecordsSinceLastCheckpoint();
            wal.append(3, WalRecordType.COMMIT, -1, null, false);
        }
        assertEquals(List.of("3 COMMIT -1 -1 []"), read(file));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("records appended after a torn one was cut off are read, also when it was the first of the log")
    void continuesAfterTornRecord(boolean isFirst) throws IOException {
        // given
        List<String> expected = new ArrayList<>();
        try (WalManager wal = new WalManager(file)) {
            if (!isFirst) {
                wal.append(1, WalRecordType.BEGIN, -1, null, false);
                expected.add("1 BEGIN -1 -1 []");
            }
            long size = wal.size();
            for (int i = 0; i < 3; i++) {
                WalManager.injectFaultForTest(WalRecordType.ROW_INSERT, WalManager.FaultKind.TORN_WRITE);

                // when
                assertThrows(SeonSqlException.class, () -> wal.append(1, WalRecordType.ROW_INSERT, 1, 1, new byte[300], false));
                assertEquals(size, wal.size());
                assertEquals(size, Files.size(file));
                size = wal.append(2, WalRecordType.ROW_INSERT, 1, i, new byte[]{7}, false);
                expected.add("2 ROW_INSERT 1 " + i + " [7]");
            }
        }

        // then
        assertEquals(expected, read(file));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("records appended after the ones that were never forced got lost are read")
    void continuesAfterLosingUnsyncedRecords(boolean isAnySynced) {
        // given
        List<String> expected = new ArrayList<>();
        try (WalManager wal = new WalManager(file)) {
            if (isAnySynced) {
                wal.append(1, WalRecordType.BEGIN, -1, null, false);
                wal.append(1, WalRecordType.COMMIT, -1, null, true);
                expected.addAll(List.of("1 BEGIN -1 -1 []", "1 COMMIT -1 -1 []"));
            }
            long syncedSize = wal.size();
            wal.append(2, WalRecordType.BEGIN, -1, null, false);
            wal.append(2, WalRecordType.COMMIT, -1, null, false);

            // when
            wal.truncateToSyncedForTest();
            assertEquals(syncedSize, wal.size());
            wal.append(3, WalRecordType.BEGIN, -1, null, false);
            wal.append(3, WalRecordType.COMMIT, -1, null, true);
            expected.addAll(List.of("3 BEGIN -1 -1 []", "3 COMMIT -1 -1 []"));
        }

        // then
        assertEquals(expected, read(file));
    }

    @Test
    @DisplayName("reading an open log does not count its unforced records as forced")
    void readingDoesNotPretendSync() {
        try (WalManager wal = new WalManager(file)) {
            wal.append(1, WalRecordType.COMMIT, -1, null, true);
            wal.append(2, WalRecordType.COMMIT, -1, null, false);
            assertEquals(2, wal.readRecordsSinceLastCheckpoint().size());
            wal.truncateToSyncedForTest();
            assertEquals(List.of("1 COMMIT -1 -1 []"), texts(wal.readRecordsSinceLastCheckpoint()));
        }
    }

    @Test
    @DisplayName("all records several threads append at once are read, each thread's in its order")
    void concurrentAppends() throws Exception {
        // given
        int threads = 8;
        int perThread = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<WalRecord> records;
        try (WalManager wal = new WalManager(file)) {
            // when
            List<Future<?>> appending = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int txId = t;
                appending.add(pool.submit(() -> {
                    long end = 0;
                    for (int i = 0; i < perThread; i++) {
                        long next = wal.append(txId, WalRecordType.ROW_INSERT, i, txId, payload(i, i % 300), i % 100 == 0);
                        assertTrue(next > end);
                        end = next;
                    }
                }));
            }
            for (Future<?> each : appending) {
                each.get(60, TimeUnit.SECONDS);
            }
            assertEquals(wal.size(), Files.size(file));
        } finally {
            pool.shutdownNow();
        }

        // then
        try (WalManager wal = new WalManager(file)) {
            records = wal.readRecordsSinceLastCheckpoint();
        }
        assertEquals(threads * perThread, records.size());
        int[] next = new int[threads];
        for (WalRecord r : records) {
            int i = next[(int) r.txId()]++;
            assertEquals(i, r.pageId());
            assertEquals(r.txId(), r.slotId());
            assertArrayEquals(payload(i, i % 300), r.payload());
        }
    }

    @Test
    @DisplayName("two logs with the same records differ, because each one starts from its own salt")
    void saltDiffers() throws IOException {
        writeLog(file, 1, new ArrayList<>());
        byte[] first = Files.readAllBytes(file);
        writeLog(file, 1, new ArrayList<>());
        assertNotEquals(ByteBuffer.wrap(first), ByteBuffer.wrap(Files.readAllBytes(file)));
    }

    /** Empties the log and writes one record of each shape, the last one with a length of two bytes. */
    private static List<String> writeLog(Path file, long txId, List<Long> ends) {
        List<WalRecord> records = List.of(
                new WalRecord(txId, WalRecordType.BEGIN, -1, -1, new byte[0]),
                new WalRecord(txId, WalRecordType.ROW_INSERT, 3, 0, payload(1, 12)),
                new WalRecord(txId, WalRecordType.ROW_DELETE, 300, 200, payload(2, 5)),
                new WalRecord(0, WalRecordType.TABLE_ADD_PAGE, 3, -1, payload(3, 1)),
                new WalRecord(txId, WalRecordType.COMMIT, -1, -1, new byte[0]),
                new WalRecord(txId, WalRecordType.ROW_INSERT, 4, 1, payload(4, 130)));
        try (WalManager wal = new WalManager(file)) {
            wal.truncate();
            for (WalRecord r : records) {
                ends.add(wal.append(r.txId(), r.type(), r.pageId(), r.slotId(), r.payload(), false));
            }
        }
        return texts(records);
    }

    private static int countUpTo(List<Long> ends, long size) {
        return (int) ends.stream().filter(end -> end <= size).count();
    }

    private static void assertRejected(Path file, byte[] content) throws IOException {
        SeonSqlException e = assertThrows(SeonSqlException.class, () -> new WalManager(file));
        assertEquals(SqlState.UNSUPPORTED_FEATURE, e.getSqlState());
        assertTrue(e.getMessage().contains("format 4 nor 5"), e.getMessage());
        assertArrayEquals(content, Files.readAllBytes(file));
    }

    private static byte[] payload(int seed, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) (seed * 31 + i * 7);
        }
        return bytes;
    }

    private static List<String> read(Path file) {
        try (WalManager wal = new WalManager(file)) {
            return texts(wal.readRecordsSinceLastCheckpoint());
        }
    }

    private static List<String> texts(List<WalRecord> records) {
        return records.stream().map(WalFormatTest::text).toList();
    }

    private static String text(WalRecord r) {
        return r.txId() + " " + r.type() + " " + r.pageId() + " " + r.slotId() + " " + Arrays.toString(r.payload());
    }
}

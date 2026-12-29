package com.seon.seonsql.wal;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.Varint;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

/**
 * Append-only log: a header (magic, format, random salt) and records of
 * length, CRC, type, transaction id, page id + 1, slot of a row and payload; all but the CRC and the type are varints.
 * @implNote a CRC covers its record and the CRC before it, the first one the salt, so no byte of an older log fits in
 */
public final class WalManager implements AutoCloseable {
    private static final int MAGIC = 0x5357414C;
    private static final int HEADER_SIZE = 12;
    private static final int CRC_SIZE = 4;
    /** Type, transaction id and page id. */
    private static final int MIN_BODY_SIZE = 3;
    private static final byte[] NO_PAYLOAD = {};
    private static final AtomicReference<Fault> FAULT_FOR_TEST = new AtomicReference<>();

    private final Path walPath;
    private final RandomAccessFile file;
    private final FileChannel channel;
    private final Object appendLock = new Object();
    private final Object syncLock = new Object();
    private volatile long writtenSize;
    private volatile long syncedSize;
    private volatile boolean broken;
    /** CRC of the record that ends at writtenSize; unused while the log is empty. */
    private int lastCrc;
    private boolean isLastCrcKnown = true;

    /** @throws SeonSqlException 0A000 when the file holds something else than a log of the current format */
    public WalManager(Path walPath) {
        this.walPath = walPath;
        if (walPath == null) {
            this.file = null;
            this.channel = null;
            return;
        }
        try {
            Path parent = walPath.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            boolean hasHeader = Files.exists(walPath) && hasHeader(walPath);
            this.file = new RandomAccessFile(walPath.toFile(), "rw");
            // channel only for force(): its reads and writes would close the file when the caller is interrupted
            this.channel = file.getChannel();
            if (hasHeader) {
                this.writtenSize = file.length();
                this.syncedSize = this.writtenSize;
                this.isLastCrcKnown = false;
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to open WAL file: " + walPath, e);
        }
    }

    /** @return false when no record was ever completed: the header is written together with the first one */
    private static boolean hasHeader(Path walPath) throws IOException {
        byte[] head;
        try (InputStream in = new FileInputStream(walPath.toFile())) {
            head = in.readNBytes(HEADER_SIZE);
        }
        if (head.length < HEADER_SIZE || Arrays.equals(head, new byte[HEADER_SIZE])) {
            return false;
        }
        ByteBuffer header = ByteBuffer.wrap(head);
        if (header.getInt() != MAGIC || !CatalogManager.isKnownVersion(header.getInt())) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "The WAL " + walPath + " has neither file format 4 nor "
                    + CatalogManager.VERSION + ", the only ones this version of SeonSQL opens; the file was not changed");
        }
        return true;
    }

    public boolean isEnabled() {
        return channel != null;
    }

    /** @return true after an I/O failure left the file in an unknown state; every later append or sync fails */
    public boolean isBroken() {
        return broken;
    }

    /** Appends one record that is not about a single row. */
    public long append(long txId, WalRecordType type, int pageId, byte[] payload, boolean sync) {
        return append(txId, type, pageId, -1, payload, sync);
    }

    /**
     * Appends one record; a partially written one is cut off again so later records stay readable.
     * Supports group commit: appendLock and syncLock are separated so concurrent commits share one fsync.
     * @return the size of the log up to and including this record, to be passed to syncTo
     * @throws SeonSqlException DATABASE_POISONED when the file could not be repaired or forced
     */
    public long append(long txId, WalRecordType type, int pageId, int slotId, byte[] payload, boolean sync) {
        if (channel == null) {
            return 0;
        }
        byte[] data = payload == null ? NO_PAYLOAD : payload;
        int bodySize = 1 + Varint.size(txId) + Varint.size(pageId + 1L) + (type.hasSlot() ? Varint.size(slotId) : 0) + data.length;
        // starts with room for the header, which only the first record of the log writes
        ByteBuffer frame = ByteBuffer.allocate(HEADER_SIZE + Varint.size(bodySize) + CRC_SIZE + bodySize).position(HEADER_SIZE);
        Varint.write(frame, bodySize);
        int crcAt = frame.position();
        frame.putInt(0).put(type.getCode());
        Varint.write(frame, txId);
        Varint.write(frame, pageId + 1L);
        if (type.hasSlot()) {
            Varint.write(frame, slotId);
        }
        frame.put(data);

        long recordEndPos;
        boolean injectedForceFailure;
        synchronized (appendLock) {
            if (broken) {
                throw brokenError(null);
            }
            if (!isLastCrcKnown) {
                readRecordsSinceLastCheckpoint();
            }
            int start = HEADER_SIZE;
            int previousCrc = lastCrc;
            if (writtenSize == 0) {
                start = 0;
                previousCrc = ThreadLocalRandom.current().nextInt();
                frame.putInt(0, MAGIC).putInt(4, CatalogManager.VERSION).putInt(8, previousCrc);
            }
            int crc = crcOf(frame.putInt(crcAt, previousCrc).array(), HEADER_SIZE);
            frame.putInt(crcAt, crc);
            int length = frame.capacity() - start;

            Fault fault = FAULT_FOR_TEST.get();
            if (fault == null || fault.type() != type || !FAULT_FOR_TEST.compareAndSet(fault, null)) {
                fault = null;
            }
            boolean tornWrite = fault != null && fault.kind() != FaultKind.FORCE_FAILURE;
            injectedForceFailure = fault != null && fault.kind() == FaultKind.FORCE_FAILURE;
            try {
                file.seek(writtenSize);
                file.write(frame.array(), start, tornWrite ? length / 2 : length);
                if (tornWrite) {
                    throw new IOException("Injected torn WAL write");
                }
                writtenSize += length;
                lastCrc = crc;
                recordEndPos = writtenSize;
            } catch (IOException e) {
                try {
                    if (fault != null && fault.kind() == FaultKind.TORN_WRITE_UNREPAIRABLE) {
                        throw new IOException("Injected WAL repair failure");
                    }
                    file.setLength(writtenSize);
                } catch (IOException repairFailure) {
                    broken = true;
                    e.addSuppressed(repairFailure);
                    throw brokenError(e);
                }
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to write WAL record", e);
            }
        }
        if (sync) {
            syncToInternal(recordEndPos, injectedForceFailure);
        }
        return recordEndPos;
    }

    private static int crcOf(byte[] frame, int start) {
        CRC32 crc = new CRC32();
        crc.update(frame, start, frame.length - start);
        return (int) crc.getValue();
    }

    /** Forces appended but not yet durable records to disk; no-op when everything is already synced. */
    public void sync() {
        syncTo(writtenSize);
    }

    /** Makes the WAL durable at least up to the given size; concurrent callers share one fsync (group commit). */
    public void syncTo(long size) {
        syncToInternal(size, false);
    }

    private void syncToInternal(long size, boolean injectedFailure) {
        if (channel == null) {
            return;
        }
        synchronized (syncLock) {
            if (broken) {
                throw brokenError(null);
            }
            if (!injectedFailure && size <= syncedSize) {
                return;
            }
            long target = writtenSize;
            force(injectedFailure, target);
        }
    }

    private void force(boolean injectedFailure, long targetSyncedSize) {
        try {
            if (injectedFailure) {
                throw new IOException("Injected WAL force failure");
            }
            fsync();
            if (targetSyncedSize > syncedSize) {
                syncedSize = targetSyncedSize;
            }
        } catch (IOException e) {
            // after a failed fsync the kernel may have dropped the dirty pages, so a later fsync proves nothing
            broken = true;
            throw brokenError(e);
        }
    }

    private SeonSqlException brokenError(IOException cause) {
        return new SeonSqlException(SqlState.DATABASE_POISONED, "WAL " + walPath + " failed an I/O operation; reopen required", cause);
    }

    public long size() {
        return writtenSize;
    }

    /** Drops every byte appended after the last force, as a power loss would. */
    public void truncateToSyncedForTest() {
        synchronized (appendLock) {
            synchronized (syncLock) {
                if (channel == null || !channel.isOpen()) {
                    return;
                }
                try {
                    file.setLength(syncedSize);
                    writtenSize = syncedSize;
                    isLastCrcKnown = writtenSize == 0;
                } catch (IOException e) {
                    throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to truncate WAL", e);
                }
            }
        }
    }

    /** Makes the next append of the given record type fail in the given way (single shot, JVM wide). */
    static void injectFaultForTest(WalRecordType type, FaultKind kind) {
        FAULT_FOR_TEST.set(new Fault(type, kind));
    }

    static void clearFaultForTest() {
        FAULT_FOR_TEST.set(null);
    }

    /** Reads up to the first record that is cut off or damaged; the next append goes there. */
    public List<WalRecord> readRecordsSinceLastCheckpoint() {
        synchronized (appendLock) {
            synchronized (syncLock) {
                return readRecordsSinceLastCheckpointLocked();
            }
        }
    }

    private List<WalRecord> readRecordsSinceLastCheckpointLocked() {
        List<WalRecord> records = new ArrayList<>();
        if (writtenSize == 0) {
            return records;
        }
        long end = HEADER_SIZE;
        int crc = 0;
        // a stream of its own: reading through the channel would close the file when the caller is interrupted
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(walPath.toFile()), 1 << 16))) {
            in.skipNBytes(HEADER_SIZE - CRC_SIZE);
            crc = in.readInt();
            while (end < writtenSize) {
                long bodySize = Varint.read(in);
                int lengthSize = Varint.size(bodySize);
                long left = Math.min(writtenSize - end, Integer.MAX_VALUE) - lengthSize - CRC_SIZE;
                if (bodySize < MIN_BODY_SIZE || bodySize > left) {
                    break;
                }
                ByteBuffer frame = ByteBuffer.allocate(lengthSize + CRC_SIZE + (int) bodySize);
                Varint.write(frame, bodySize);
                frame.putInt(crc);
                int storedCrc = in.readInt();
                in.readFully(frame.array(), frame.position(), (int) bodySize);
                WalRecordType type = WalRecordType.fromCode(frame.get());
                if (type == null || crcOf(frame.array(), 0) != storedCrc) {
                    break;
                }
                long txId = Varint.read(frame);
                int pageId = (int) (Varint.read(frame) - 1);
                int slotId = type.hasSlot() ? (int) Varint.read(frame) : -1;
                if (type == WalRecordType.CHECKPOINT) {
                    records.clear();
                } else {
                    records.add(new WalRecord(txId, type, pageId, slotId,
                            Arrays.copyOfRange(frame.array(), frame.position(), frame.limit())));
                }
                crc = storedCrc;
                end += frame.capacity();
            }
        } catch (EOFException | IllegalArgumentException e) {
            // the length itself is cut off or damaged: the log ends before it
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to read WAL", e);
        }
        lastCrc = crc;
        isLastCrcKnown = true;
        writtenSize = end;
        syncedSize = Math.min(syncedSize, end);
        return records;
    }

    public void truncate() {
        synchronized (appendLock) {
            synchronized (syncLock) {
                if (channel == null) {
                    return;
                }
                if (broken) {
                    throw brokenError(null);
                }
                try {
                    file.setLength(0);
                    fsync();
                    writtenSize = 0;
                    syncedSize = 0;
                    isLastCrcKnown = true;
                } catch (IOException e) {
                    // file length and the tracked sizes no longer agree, so the next append could leave a hole
                    broken = true;
                    throw brokenError(e);
                }
            }
        }
    }

    /** force() lowers a pending interrupt first: an interrupted force closes the channel and with it the WAL file. */
    private void fsync() throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            channel.force(true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        synchronized (appendLock) {
            synchronized (syncLock) {
                if (channel == null) {
                    return;
                }
                try {
                    if (channel.isOpen()) {
                        if (!broken) {
                            fsync();
                        }
                        channel.close();
                    }
                    file.close();
                } catch (IOException e) {
                    throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to close WAL", e);
                }
            }
        }
    }

    enum FaultKind { TORN_WRITE, TORN_WRITE_UNREPAIRABLE, FORCE_FAILURE }

    private record Fault(WalRecordType type, FaultKind kind) {
    }
}

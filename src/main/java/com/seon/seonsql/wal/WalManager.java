package com.seon.seonsql.wal;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

public final class WalManager implements AutoCloseable {
    private static final int FIXED_BODY_HEADER = 21;
    private static final AtomicReference<Fault> FAULT_FOR_TEST = new AtomicReference<>();

    private final Path walPath;
    private final RandomAccessFile file;
    private final FileChannel channel;
    private final Object appendLock = new Object();
    private final Object syncLock = new Object();
    private final AtomicLong lsnCounter = new AtomicLong(0);
    private volatile long writtenSize;
    private volatile long syncedSize;
    private volatile boolean broken;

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
            this.file = new RandomAccessFile(walPath.toFile(), "rw");
            // channel only for force(): its reads and writes would close the file when the caller is interrupted
            this.channel = file.getChannel();
            this.writtenSize = file.length();
            this.syncedSize = this.writtenSize;
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to open WAL file: " + walPath, e);
        }
    }

    public boolean isEnabled() {
        return channel != null;
    }

    /** @return true after an I/O failure left the file in an unknown state; every later append or sync fails */
    public boolean isBroken() {
        return broken;
    }

    /**
     * Appends one record; a partially written frame is cut off again so later records stay readable.
     * Supports group commit: appendLock and syncLock are separated so concurrent commits share one fsync.
     * @throws SeonSqlException DATABASE_POISONED when the file could not be repaired or forced
     */
    public long append(long txId, WalRecordType type, int pageId, byte[] payload, boolean sync) {
        return appendInternal(txId, type, pageId, payload, sync, null);
    }

    /** Appends one record without syncing and returns the WAL end offset covering this record. */
    public long appendNoSyncAndGetPos(long txId, WalRecordType type, int pageId, byte[] payload) {
        long[] endPos = new long[1];
        appendInternal(txId, type, pageId, payload, false, endPos);
        return endPos[0];
    }

    private long appendInternal(long txId, WalRecordType type, int pageId, byte[] payload, boolean sync, long[] outEndPos) {
        long lsn;
        long recordEndPos;
        boolean injectedForceFailure;
        synchronized (appendLock) {
            lsn = lsnCounter.incrementAndGet();
            if (channel == null) {
                if (outEndPos != null) {
                    outEndPos[0] = 0L;
                }
                return lsn;
            }
            if (broken) {
                throw brokenError(null);
            }
            byte[] data = payload == null ? new byte[0] : payload;
            int bodyLen = FIXED_BODY_HEADER + data.length;
            ByteBuffer body = ByteBuffer.allocate(bodyLen);
            body.putLong(lsn);
            body.putLong(txId);
            body.put(type.getCode());
            body.putInt(pageId);
            body.put(data);
            byte[] bodyBytes = body.array();

            CRC32 crc = new CRC32();
            crc.update(bodyBytes);
            long checksum = crc.getValue();

            byte[] frame = ByteBuffer.allocate(4 + bodyLen + 8).putInt(bodyLen).put(bodyBytes).putLong(checksum).array();

            Fault fault = FAULT_FOR_TEST.get();
            if (fault == null || fault.type() != type || !FAULT_FOR_TEST.compareAndSet(fault, null)) {
                fault = null;
            }
            boolean tornWrite = fault != null && fault.kind() != FaultKind.FORCE_FAILURE;
            injectedForceFailure = fault != null && fault.kind() == FaultKind.FORCE_FAILURE;
            try {
                file.seek(writtenSize);
                file.write(frame, 0, tornWrite ? frame.length / 2 : frame.length);
                if (tornWrite) {
                    throw new IOException("Injected torn WAL write");
                }
                writtenSize += frame.length;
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
        if (outEndPos != null) {
            outEndPos[0] = recordEndPos;
        }
        if (sync) {
            syncToInternal(recordEndPos, injectedForceFailure);
        }
        return lsn;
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

    public List<WalRecord> readRecordsSinceLastCheckpoint() {
        synchronized (appendLock) {
            synchronized (syncLock) {
                return readRecordsSinceLastCheckpointLocked();
            }
        }
    }

    private List<WalRecord> readRecordsSinceLastCheckpointLocked() {
        List<WalRecord> all = new ArrayList<>();
        if (channel == null) {
            return all;
        }
        try {
            long fileSize = file.length();
            long pos = 0;
            int lastCheckpointIdx = -1;
            long maxLsn = 0;

            while (pos + 4 <= fileSize) {
                ByteBuffer lenBuf = ByteBuffer.allocate(4);
                if (readFully(lenBuf, pos) < 4) {
                    break;
                }
                lenBuf.flip();
                int bodyLen = lenBuf.getInt();
                if (bodyLen < FIXED_BODY_HEADER || pos + 4L + bodyLen + 8L > fileSize) {
                    break;
                }
                ByteBuffer rest = ByteBuffer.allocate(bodyLen + 8);
                if (readFully(rest, pos + 4) < bodyLen + 8) {
                    break;
                }
                rest.flip();
                byte[] bodyBytes = new byte[bodyLen];
                rest.get(bodyBytes);
                long storedCrc = rest.getLong();

                CRC32 crc = new CRC32();
                crc.update(bodyBytes);
                if (crc.getValue() != storedCrc) {
                    break;
                }

                ByteBuffer body = ByteBuffer.wrap(bodyBytes);
                long lsn = body.getLong();
                long txId = body.getLong();
                WalRecordType type = WalRecordType.fromCode(body.get());
                int pageId = body.getInt();
                if (type == null) {
                    break;
                }
                byte[] payload = new byte[bodyLen - FIXED_BODY_HEADER];
                body.get(payload);

                if (lsn > maxLsn) {
                    maxLsn = lsn;
                }
                all.add(new WalRecord(lsn, txId, type, pageId, payload));
                if (type == WalRecordType.CHECKPOINT) {
                    lastCheckpointIdx = all.size() - 1;
                }
                pos += 4L + bodyLen + 8L;
            }
            lsnCounter.set(maxLsn);
            if (lastCheckpointIdx >= 0) {
                return new ArrayList<>(all.subList(lastCheckpointIdx + 1, all.size()));
            }
            return all;
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to read WAL", e);
        }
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
                } catch (IOException e) {
                    // file length and the tracked sizes no longer agree, so the next append could leave a hole
                    broken = true;
                    throw brokenError(e);
                }
            }
        }
    }

    private int readFully(ByteBuffer buf, long offset) throws IOException {
        file.seek(offset);
        int total = 0;
        while (buf.hasRemaining()) {
            int n = file.read(buf.array(), buf.position(), buf.remaining());
            if (n < 0) {
                break;
            }
            buf.position(buf.position() + n);
            total += n;
        }
        return total;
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

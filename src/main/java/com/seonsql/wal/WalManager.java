package com.seonsql.wal;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

public final class WalManager implements AutoCloseable {
    private static final int FIXED_BODY_HEADER = 21;

    private final Path walPath;
    private final RandomAccessFile file;
    private final FileChannel channel;
    private final AtomicLong lsnCounter = new AtomicLong(0);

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
            this.channel = file.getChannel();
            this.channel.position(this.channel.size());
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to open WAL file: " + walPath, e);
        }
    }

    public boolean isEnabled() {
        return channel != null;
    }

    public synchronized long append(long txId, WalRecordType type, int pageId, byte[] payload, boolean sync) {
        long lsn = lsnCounter.incrementAndGet();
        if (channel == null) {
            return lsn;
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

        ByteBuffer frame = ByteBuffer.allocate(4 + bodyLen + 8);
        frame.putInt(bodyLen);
        frame.put(bodyBytes);
        frame.putLong(checksum);
        frame.flip();

        try {
            channel.position(channel.size());
            while (frame.hasRemaining()) {
                channel.write(frame);
            }
            if (sync) {
                channel.force(true);
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to write WAL record", e);
        }
        return lsn;
    }

    public synchronized List<WalRecord> readRecordsSinceLastCheckpoint() {
        List<WalRecord> all = new ArrayList<>();
        if (channel == null) {
            return all;
        }
        try {
            long fileSize = channel.size();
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

    public synchronized void truncate() {
        if (channel == null) {
            return;
        }
        try {
            channel.truncate(0);
            channel.position(0);
            channel.force(true);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to truncate WAL", e);
        }
    }

    private int readFully(ByteBuffer buf, long offset) throws IOException {
        int total = 0;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, offset + total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    @Override
    public synchronized void close() {
        if (channel == null) {
            return;
        }
        try {
            if (channel.isOpen()) {
                channel.force(true);
                channel.close();
            }
            file.close();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to close WAL", e);
        }
    }
}

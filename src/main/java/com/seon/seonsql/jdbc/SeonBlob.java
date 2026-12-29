package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.SQLException;
import java.util.Arrays;

/** Bytes held in memory; a change reaches the database only when the Blob is bound to a statement again. */
final class SeonBlob implements Blob {
    /** Null once freed. */
    private byte[] value;

    /** @param value not copied */
    SeonBlob(byte[] value) {
        this.value = value;
    }

    /** @return the shared array; setBytes and truncate replace it and never write into it */
    byte[] value() throws SQLException {
        if (value == null) {
            throw SeonSqlException.toSQLException("The Blob was freed", SqlState.OBJECT_CLOSED);
        }
        return value;
    }

    @Override
    public long length() throws SQLException {
        return value().length;
    }

    @Override
    public byte[] getBytes(long pos, int length) throws SQLException {
        int from = SeonClob.offset(pos, value().length);
        SeonClob.checkRange(0, length, Integer.MAX_VALUE);
        return Arrays.copyOfRange(value, from, from + Math.min(length, value.length - from));
    }

    @Override
    public InputStream getBinaryStream() throws SQLException {
        return new ByteArrayInputStream(value());
    }

    @Override
    public InputStream getBinaryStream(long pos, long length) throws SQLException {
        int from = SeonClob.offset(pos, value().length);
        SeonClob.checkRange(from, length, value.length);
        return new ByteArrayInputStream(value, from, (int) length);
    }

    @Override
    public long position(byte[] searched, long start) throws SQLException {
        if (searched == null) {
            throw SeonSqlException.toSQLException("position requires bytes to look for", SqlState.NULL_ARGUMENT);
        }
        int from = SeonClob.offset(Math.min(start, value().length + 1L), value.length);
        // one character for each byte
        int found = new String(value, StandardCharsets.ISO_8859_1)
                .indexOf(new String(searched, StandardCharsets.ISO_8859_1), from);
        return found < 0 ? -1 : found + 1;
    }

    @Override
    public long position(Blob searched, long start) throws SQLException {
        return position(searched == null ? null : searched.getBytes(1, (int) searched.length()), start);
    }

    @Override
    public int setBytes(long pos, byte[] bytes) throws SQLException {
        return setBytes(pos, bytes, 0, bytes == null ? 0 : bytes.length);
    }

    @Override
    public int setBytes(long pos, byte[] bytes, int offset, int length) throws SQLException {
        int from = SeonClob.offset(pos, value().length);
        if (bytes == null) {
            throw SeonSqlException.toSQLException("setBytes requires bytes", SqlState.NULL_ARGUMENT);
        }
        SeonClob.checkRange(offset, length, bytes.length);
        // a copy, for streams and statements may still read the old bytes
        byte[] changed = Arrays.copyOf(value, Math.max(value.length, from + length));
        System.arraycopy(bytes, offset, changed, from, length);
        value = changed;
        return length;
    }

    /** The bytes arrive in the Blob on flush and close. */
    @Override
    public OutputStream setBinaryStream(long pos) throws SQLException {
        SeonClob.offset(pos, value().length);
        return new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                try {
                    setBytes(pos, buf, 0, count);
                } catch (SQLException e) {
                    throw new IOException(e);
                }
            }

            @Override
            public void close() throws IOException {
                flush();
            }
        };
    }

    @Override
    public void truncate(long length) throws SQLException {
        SeonClob.checkRange(0, length, value().length);
        value = Arrays.copyOf(value, (int) length);
    }

    @Override
    public void free() {
        value = null;
    }
}

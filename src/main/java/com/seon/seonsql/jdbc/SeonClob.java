package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.SQLException;

/** Text held in memory; a change reaches the database only when the Clob is bound to a statement again. */
final class SeonClob implements NClob {
    /** Null once freed. */
    private String value;

    SeonClob(String value) {
        this.value = value;
    }

    private String value() throws SQLException {
        if (value == null) {
            throw SeonSqlException.toSQLException("The Clob was freed", SqlState.OBJECT_CLOSED);
        }
        return value;
    }

    /**
     * @param pos from 1
     * @return the same position from 0, at most length
     */
    static int offset(long pos, int length) throws SQLException {
        if (pos < 1 || pos - 1 > length) {
            throw SeonSqlException.toSQLException("Position " + pos + " is outside of a value of length " + length,
                    SqlState.INVALID_ARGUMENT);
        }
        return (int) (pos - 1);
    }

    /** @throws SQLException unless count things from offset on lie within size */
    static void checkRange(long offset, long count, long size) throws SQLException {
        if (offset < 0 || count < 0 || count > size - offset) {
            throw SeonSqlException.toSQLException("Range of " + count + " from " + offset + " is outside of " + size,
                    SqlState.INVALID_ARGUMENT);
        }
    }

    @Override
    public long length() throws SQLException {
        return value().length();
    }

    @Override
    public String getSubString(long pos, int length) throws SQLException {
        int from = offset(pos, value().length());
        checkRange(0, length, Integer.MAX_VALUE);
        return value.substring(from, from + Math.min(length, value.length() - from));
    }

    @Override
    public Reader getCharacterStream() throws SQLException {
        return new StringReader(value());
    }

    @Override
    public Reader getCharacterStream(long pos, long length) throws SQLException {
        int from = offset(pos, value().length());
        checkRange(from, length, value.length());
        return new StringReader(value.substring(from, from + (int) length));
    }

    /** UTF-8, which leaves ASCII text as it is and loses no other. */
    @Override
    public InputStream getAsciiStream() throws SQLException {
        return new ByteArrayInputStream(value().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public long position(String searched, long start) throws SQLException {
        if (searched == null) {
            throw SeonSqlException.toSQLException("position requires a text to look for", SqlState.NULL_ARGUMENT);
        }
        int found = value().indexOf(searched, offset(Math.min(start, value.length() + 1L), value.length()));
        return found < 0 ? -1 : found + 1;
    }

    @Override
    public long position(Clob searched, long start) throws SQLException {
        return position(searched == null ? null : searched.getSubString(1, (int) searched.length()), start);
    }

    @Override
    public int setString(long pos, String text) throws SQLException {
        return setString(pos, text, 0, text == null ? 0 : text.length());
    }

    @Override
    public int setString(long pos, String text, int offset, int length) throws SQLException {
        int from = offset(pos, value().length());
        if (text == null) {
            throw SeonSqlException.toSQLException("setString requires a text", SqlState.NULL_ARGUMENT);
        }
        checkRange(offset, length, text.length());
        int end = Math.min(value.length(), from + length);
        value = value.substring(0, from).concat(text.substring(offset, offset + length)).concat(value.substring(end));
        return length;
    }

    /** The text arrives in the Clob on flush and close. */
    @Override
    public Writer setCharacterStream(long pos) throws SQLException {
        offset(pos, value().length());
        return new FilterWriter(new StringWriter()) {
            @Override
            public void flush() throws IOException {
                try {
                    setString(pos, out.toString());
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

    /** Takes UTF-8, as getAsciiStream returns it; the text arrives in the Clob on flush and close. */
    @Override
    public OutputStream setAsciiStream(long pos) throws SQLException {
        offset(pos, value().length());
        return new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                try {
                    setString(pos, toString(StandardCharsets.UTF_8));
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
        checkRange(0, length, value().length());
        value = value.substring(0, (int) length);
    }

    @Override
    public void free() {
        value = null;
    }
}

package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

public final class SeonPreparedStatement extends SeonStatement implements PreparedStatement {
    private final String sql;
    private final int paramCount;
    private final List<Value> parameters;

    public SeonPreparedStatement(SeonConnection connection, String sql) throws SQLException {
        super(connection);
        this.sql = sql;
        try {
            this.paramCount = connection.countParameters(sql);
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
        this.parameters = new ArrayList<>(Collections.nCopies(this.paramCount, Value.NULL));
    }

    private static Value bind(Object x) throws SQLException {
        try {
            return Value.fromJavaObject(x);
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    /** Wall clock of the instant in the calendar's zone; a null calendar means the JVM zone. */
    private static LocalDateTime wallClock(java.util.Date x, Calendar cal) {
        ZoneId zone = cal == null ? ZoneId.systemDefault() : cal.getTimeZone().toZoneId();
        return Instant.ofEpochMilli(x.getTime()).atZone(zone).toLocalDateTime();
    }

    private static void requireLength(long length) throws SQLException {
        if (length < 0) {
            throw SeonSqlException.toSQLException("Stream length must not be negative: " + length, SqlState.INVALID_ARGUMENT);
        }
    }

    /** @return the next length bytes, or as many as there are; null for a null stream */
    private static byte[] readBytes(InputStream in, long length) throws SQLException {
        requireLength(length);
        if (in == null) {
            return null;
        }
        try {
            if (length > in.available()) {
                return length >= Integer.MAX_VALUE ? in.readAllBytes() : in.readNBytes((int) length);
            }
            // readNBytes(int) would collect chunks and copy them once more
            byte[] bytes = new byte[(int) length];
            int count = in.readNBytes(bytes, 0, bytes.length);
            return count == bytes.length ? bytes : Arrays.copyOf(bytes, count);
        } catch (IOException e) {
            throw unreadable(e);
        }
    }

    private static SQLException unreadable(IOException e) {
        return SeonSqlException.toSQLException("The stream of a parameter could not be read: " + e,
                SqlState.INTERNAL_ERROR.getCode(), e);
    }

    private void setParam(int parameterIndex, Value value) throws SQLException {
        ensureOpen();
        if (parameterIndex < 1) {
            throw new SQLException("Parameter index out of range: " + parameterIndex);
        }
        while (parameters.size() < parameterIndex) {
            parameters.add(Value.NULL);
        }
        parameters.set(parameterIndex - 1, value == null ? Value.NULL : value);
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        return runQuery(sql, new ArrayList<>(parameters));
    }

    @Override
    public int executeUpdate() throws SQLException {
        return runUpdate(sql, new ArrayList<>(parameters));
    }

    @Override
    public boolean execute() throws SQLException {
        return runAny(sql, new ArrayList<>(parameters));
    }

    @Override
    public void setNull(int parameterIndex, int sqlType) throws SQLException {
        setParam(parameterIndex, Value.NULL);
    }

    @Override
    public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException {
        setParam(parameterIndex, Value.NULL);
    }

    @Override
    public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        setParam(parameterIndex, Value.ofBoolean(x));
    }

    @Override
    public void setByte(int parameterIndex, byte x) throws SQLException {
        setParam(parameterIndex, Value.ofInt(x));
    }

    @Override
    public void setShort(int parameterIndex, short x) throws SQLException {
        setParam(parameterIndex, Value.ofInt(x));
    }

    @Override
    public void setInt(int parameterIndex, int x) throws SQLException {
        setParam(parameterIndex, Value.ofInt(x));
    }

    @Override
    public void setLong(int parameterIndex, long x) throws SQLException {
        setParam(parameterIndex, Value.ofBigInt(x));
    }

    @Override
    public void setFloat(int parameterIndex, float x) throws SQLException {
        setParam(parameterIndex, Value.ofDouble(x));
    }

    @Override
    public void setDouble(int parameterIndex, double x) throws SQLException {
        setParam(parameterIndex, Value.ofDouble(x));
    }

    @Override
    public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setString(int parameterIndex, String x) throws SQLException {
        setParam(parameterIndex, x == null ? Value.NULL : Value.ofVarchar(x));
    }

    @Override
    public void setNString(int parameterIndex, String value) throws SQLException {
        setString(parameterIndex, value);
    }

    @Override
    public void setBytes(int parameterIndex, byte[] x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setDate(int parameterIndex, Date x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException {
        if (x == null || cal == null) {
            setDate(parameterIndex, x);
            return;
        }
        setParam(parameterIndex, bind(wallClock(x, cal).toLocalDate()));
    }

    @Override
    public void setTime(int parameterIndex, Time x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException {
        setParam(parameterIndex, x == null || cal == null ? bind(x) : Value.ofTime(wallClock(x, cal).toLocalTime()));
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException {
        if (x == null || cal == null) {
            setTimestamp(parameterIndex, x);
            return;
        }
        setParam(parameterIndex, bind(wallClock(x, cal).withNano(x.getNanos())));
    }

    @Override
    public void setObject(int parameterIndex, Object x) throws SQLException {
        setParam(parameterIndex, bind(x));
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        switch (targetSqlType) {
            case Types.TIME -> {
                try {
                    setParam(parameterIndex, Value.coerce(Value.fromJavaObject(x), DataType.TIME));
                } catch (RuntimeException e) {
                    throw SeonSqlException.toSQLException(e);
                }
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                if (x instanceof InputStream in) {
                    setBinaryStream(parameterIndex, in);
                } else if (x instanceof Blob blob) {
                    setBlob(parameterIndex, blob);
                } else {
                    setObject(parameterIndex, x);
                }
            }
            default -> setObject(parameterIndex, x);
        }
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength) throws SQLException {
        setObject(parameterIndex, x, targetSqlType);
    }

    @Override
    public void clearParameters() {
        for (int i = 0; i < parameters.size(); i++) {
            parameters.set(i, Value.NULL);
        }
    }

    @Override
    public void addBatch() throws SQLException {
        ensureOpen();
        batch.add(new BatchEntry(sql, new ArrayList<>(parameters)));
    }

    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        if (currentResultSet != null) {
            return currentResultSet.getMetaData();
        }
        return new SeonResultSetMetaData(Collections.emptyList());
    }

    @Override
    public ParameterMetaData getParameterMetaData() {
        return new SeonParameterMetaData(Math.max(paramCount, parameters.size()));
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setAsciiStream(parameterIndex, x, (long) length);
    }

    @Override
    @Deprecated
    public void setUnicodeStream(int parameterIndex, InputStream x, int length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setBinaryStream(parameterIndex, x, (long) length);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, int length) throws SQLException {
        setCharacterStream(parameterIndex, reader, (long) length);
    }

    @Override
    public void setRef(int parameterIndex, Ref x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        if (x instanceof SeonBlob blob) {
            setParam(parameterIndex, Value.ofOwnBytes(blob.value()));
        } else {
            setBinaryStream(parameterIndex, x == null ? null : x.getBinaryStream());
        }
    }

    @Override
    public void setClob(int parameterIndex, Clob x) throws SQLException {
        if (x instanceof SeonClob clob) {
            setString(parameterIndex, clob.getSubString(1, (int) clob.length()));
        } else {
            setCharacterStream(parameterIndex, x == null ? null : x.getCharacterStream());
        }
    }

    @Override
    public void setArray(int parameterIndex, Array x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setURL(int parameterIndex, URL x) throws SQLException {
        setString(parameterIndex, x == null ? null : x.toString());
    }

    @Override
    public void setRowId(int parameterIndex, RowId x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value, long length) throws SQLException {
        setCharacterStream(parameterIndex, value, length);
    }

    @Override
    public void setNClob(int parameterIndex, NClob value) throws SQLException {
        setClob(parameterIndex, value);
    }

    @Override
    public void setClob(int parameterIndex, Reader reader, long length) throws SQLException {
        setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream, long length) throws SQLException {
        setBinaryStream(parameterIndex, inputStream, length);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException {
        setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        byte[] bytes = readBytes(x, length);
        setString(parameterIndex, bytes == null ? null : new String(bytes, StandardCharsets.UTF_8));
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, long length) throws SQLException {
        byte[] bytes = readBytes(x, length);
        setParam(parameterIndex, bytes == null ? Value.NULL : Value.ofOwnBytes(bytes));
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, long length) throws SQLException {
        requireLength(length);
        if (reader == null) {
            setString(parameterIndex, null);
            return;
        }
        StringBuilder text = new StringBuilder();
        char[] chunk = new char[(int) Math.min(length, 8192)];
        try {
            long left = length;
            while (left > 0) {
                int count = reader.read(chunk, 0, (int) Math.min(left, chunk.length));
                if (count < 0) {
                    break;
                }
                text.append(chunk, 0, count);
                left -= count;
            }
        } catch (IOException e) {
            throw unreadable(e);
        }
        setString(parameterIndex, text.toString());
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        setAsciiStream(parameterIndex, x, Long.MAX_VALUE);
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        setBinaryStream(parameterIndex, x, Long.MAX_VALUE);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader) throws SQLException {
        setCharacterStream(parameterIndex, reader, Long.MAX_VALUE);
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException {
        setCharacterStream(parameterIndex, value);
    }

    @Override
    public void setClob(int parameterIndex, Reader reader) throws SQLException {
        setCharacterStream(parameterIndex, reader);
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException {
        setBinaryStream(parameterIndex, inputStream);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader) throws SQLException {
        setCharacterStream(parameterIndex, reader);
    }
}

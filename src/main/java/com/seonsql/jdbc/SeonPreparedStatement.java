package com.seonsql.jdbc;

import com.seonsql.engine.QueryResult;
import com.seonsql.sql.SqlParser;
import com.seonsql.type.Value;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

public final class SeonPreparedStatement extends SeonStatement implements PreparedStatement {
    private final String sql;
    private final int paramCount;
    private final List<Value> parameters;
    private final List<List<Value>> batchParameters = new ArrayList<>();

    public SeonPreparedStatement(SeonConnection connection, String sql) {
        super(connection);
        this.sql = sql;
        this.paramCount = SqlParser.countParameters(sql);
        this.parameters = new ArrayList<>(Collections.nCopies(this.paramCount, Value.NULL));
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
        ensureOpen();
        QueryResult result = connection.executeSql(sql, new ArrayList<>(parameters));
        applyResult(result);
        if (currentResultSet == null) {
            return new SeonResultSet(this, Collections.emptyList(), Collections.emptyList());
        }
        return currentResultSet;
    }

    @Override
    public int executeUpdate() throws SQLException {
        ensureOpen();
        QueryResult result = connection.executeSql(sql, new ArrayList<>(parameters));
        applyResult(result);
        return Math.max(0, currentUpdateCount);
    }

    @Override
    public boolean execute() throws SQLException {
        ensureOpen();
        QueryResult result = connection.executeSql(sql, new ArrayList<>(parameters));
        return applyResult(result);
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
        setParam(parameterIndex, x == null ? Value.NULL : Value.ofDecimal(x));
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
        if (x == null) {
            setParam(parameterIndex, Value.NULL);
            return;
        }
        if (x.length == 16) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(x);
            long msb = bb.getLong();
            long lsb = bb.getLong();
            setParam(parameterIndex, Value.ofVarchar(new java.util.UUID(msb, lsb).toString()));
            return;
        }
        setParam(parameterIndex, Value.ofVarchar(java.util.Base64.getEncoder().encodeToString(x)));
    }

    @Override
    public void setDate(int parameterIndex, Date x) throws SQLException {
        setParam(parameterIndex, x == null ? Value.NULL : Value.ofDate(x));
    }

    @Override
    public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException {
        setDate(parameterIndex, x);
    }

    @Override
    public void setTime(int parameterIndex, Time x) throws SQLException {
        setParam(parameterIndex, x == null ? Value.NULL : Value.ofVarchar(x.toString()));
    }

    @Override
    public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException {
        setTime(parameterIndex, x);
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        setParam(parameterIndex, x == null ? Value.NULL : Value.ofTimestamp(x));
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException {
        setTimestamp(parameterIndex, x);
    }

    @Override
    public void setObject(int parameterIndex, Object x) throws SQLException {
        setParam(parameterIndex, Value.fromJavaObject(x));
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        setParam(parameterIndex, Value.fromJavaObject(x));
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength) throws SQLException {
        setParam(parameterIndex, Value.fromJavaObject(x));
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
        batchParameters.add(new ArrayList<>(parameters));
    }

    @Override
    public void clearBatch() {
        super.clearBatch();
        batchParameters.clear();
    }

    @Override
    public int[] executeBatch() throws SQLException {
        ensureOpen();
        if (batchParameters.isEmpty()) {
            return super.executeBatch();
        }
        int[] counts = new int[batchParameters.size()];
        List<Value> allGenKeys = new ArrayList<>();
        for (int i = 0; i < batchParameters.size(); i++) {
            QueryResult res = connection.executeSql(sql, batchParameters.get(i));
            applyResult(res);
            counts[i] = Math.max(0, res.getUpdateCount());
            allGenKeys.addAll(res.getGeneratedKeys());
        }
        this.lastGeneratedKeys = allGenKeys;
        batchParameters.clear();
        return counts;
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
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    @Deprecated
    public void setUnicodeStream(int parameterIndex, InputStream x, int length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, int length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setRef(int parameterIndex, Ref x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setClob(int parameterIndex, Clob x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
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
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setNClob(int parameterIndex, NClob value) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setClob(int parameterIndex, Reader reader, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, long length) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setClob(int parameterIndex, Reader reader) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }
}

package com.seon.seonsql.jdbc;

import com.seon.seonsql.engine.QueryResult;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;

public final class SeonResultSetMetaData implements ResultSetMetaData {
    private final List<QueryResult.ResultColumn> columns;

    public SeonResultSetMetaData(List<QueryResult.ResultColumn> columns) {
        this.columns = columns;
    }

    private QueryResult.ResultColumn col(int column) throws SQLException {
        if (column < 1 || column > columns.size()) {
            throw new SQLException("Column index out of range: " + column);
        }
        return columns.get(column - 1);
    }

    @Override
    public int getColumnCount() {
        return columns.size();
    }

    @Override
    public boolean isAutoIncrement(int column) {
        return false;
    }

    @Override
    public boolean isCaseSensitive(int column) {
        return true;
    }

    @Override
    public boolean isSearchable(int column) {
        return true;
    }

    @Override
    public boolean isCurrency(int column) {
        return false;
    }

    @Override
    public int isNullable(int column) throws SQLException {
        return col(column).nullable() ? columnNullable : columnNoNulls;
    }

    @Override
    public boolean isSigned(int column) throws SQLException {
        return col(column).type().isNumeric();
    }

    @Override
    public int getColumnDisplaySize(int column) throws SQLException {
        return col(column).type().getDisplaySize();
    }

    @Override
    public String getColumnLabel(int column) throws SQLException {
        return col(column).label();
    }

    @Override
    public String getColumnName(int column) throws SQLException {
        return col(column).columnName();
    }

    @Override
    public String getSchemaName(int column) {
        return "PUBLIC";
    }

    @Override
    public int getPrecision(int column) throws SQLException {
        return col(column).type().getDisplaySize();
    }

    @Override
    public int getScale(int column) {
        return 0;
    }

    @Override
    public String getTableName(int column) throws SQLException {
        return col(column).tableName();
    }

    @Override
    public String getCatalogName(int column) {
        return "PUBLIC";
    }

    @Override
    public int getColumnType(int column) throws SQLException {
        return col(column).type().getJdbcType();
    }

    @Override
    public String getColumnTypeName(int column) throws SQLException {
        return col(column).type().getSqlName();
    }

    @Override
    public boolean isReadOnly(int column) {
        return true;
    }

    @Override
    public boolean isWritable(int column) {
        return false;
    }

    @Override
    public boolean isDefinitelyWritable(int column) {
        return false;
    }

    @Override
    public String getColumnClassName(int column) throws SQLException {
        return col(column).type().getJavaClassName();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Cannot unwrap to " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}

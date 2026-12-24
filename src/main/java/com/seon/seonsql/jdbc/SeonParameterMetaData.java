package com.seon.seonsql.jdbc;

import java.sql.ParameterMetaData;
import java.sql.SQLException;
import java.sql.Types;

public final class SeonParameterMetaData implements ParameterMetaData {
    private final int count;

    public SeonParameterMetaData(int count) {
        this.count = count;
    }

    @Override
    public int getParameterCount() {
        return count;
    }

    @Override
    public int isNullable(int param) {
        return parameterNullableUnknown;
    }

    @Override
    public boolean isSigned(int param) {
        return true;
    }

    @Override
    public int getPrecision(int param) {
        return 0;
    }

    @Override
    public int getScale(int param) {
        return 0;
    }

    @Override
    public int getParameterType(int param) {
        return Types.OTHER;
    }

    @Override
    public String getParameterTypeName(int param) {
        return "OTHER";
    }

    @Override
    public String getParameterClassName(int param) {
        return Object.class.getName();
    }

    @Override
    public int getParameterMode(int param) {
        return parameterModeIn;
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

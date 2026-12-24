package com.seon.seonsql.catalog;

import com.seon.seonsql.type.DataType;

public final class ColumnDefinition {
    private final String name;
    private final DataType type;
    private final boolean nullable;
    private final boolean primaryKey;
    private final boolean autoIncrement;
    private final boolean unique;
    private final String defaultLiteral;
    private final int length;
    private final int precision;
    private final int scale;

    public ColumnDefinition(
            String name,
            DataType type,
            boolean nullable,
            boolean primaryKey,
            boolean autoIncrement,
            boolean unique,
            String defaultLiteral,
            int length,
            int precision,
            int scale
    ) {
        this.name = name;
        this.type = type;
        this.nullable = !primaryKey && nullable;
        this.primaryKey = primaryKey;
        this.autoIncrement = autoIncrement;
        this.unique = primaryKey || unique;
        this.defaultLiteral = defaultLiteral;
        this.length = length;
        this.precision = precision;
        this.scale = scale;
    }

    public String getName() {
        return name;
    }

    public DataType getType() {
        return type;
    }

    public boolean isNullable() {
        return nullable;
    }

    public boolean isPrimaryKey() {
        return primaryKey;
    }

    public boolean isAutoIncrement() {
        return autoIncrement;
    }

    public boolean isUnique() {
        return unique;
    }

    public String getDefaultLiteral() {
        return defaultLiteral;
    }

    public int getLength() {
        return length;
    }

    public int getPrecision() {
        return precision;
    }

    public int getScale() {
        return scale;
    }

    public ColumnDefinition withPrimaryKey(boolean pk) {
        return new ColumnDefinition(name, type, !pk && nullable, pk, autoIncrement, pk || unique, defaultLiteral, length, precision, scale);
    }

    public ColumnDefinition withUnique(boolean u) {
        return new ColumnDefinition(name, type, nullable, primaryKey, autoIncrement, u || primaryKey, defaultLiteral, length, precision, scale);
    }
}

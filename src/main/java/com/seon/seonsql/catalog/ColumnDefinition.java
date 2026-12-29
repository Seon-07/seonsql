package com.seon.seonsql.catalog;

import com.seon.seonsql.type.DataType;

import java.sql.Types;

public final class ColumnDefinition {
    /** The scale of a column declared as BINARY or as BLOB; small, since the catalog file keeps it. */
    public static final int BINARY_SCALE = 1;
    public static final int BLOB_SCALE = 2;
    /** The scale of a VARCHAR column declared by one of these names, 0 for any other. */
    public static final int UUID_SCALE = 1;
    public static final int CHAR_SCALE = 2;
    public static final int CLOB_SCALE = 3;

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

    /** @return digits after the point, of a TIME those after the seconds, of a BINARY or VARCHAR one of the constants above or 0 */
    public int getScale() {
        return scale;
    }

    /** @return the java.sql.Types of the declaration; a BINARY, a BLOB and a VARBINARY column differ in nothing else */
    public int getJdbcType() {
        if (type != DataType.BINARY || scale == 0) {
            return type.getJdbcType();
        }
        return scale == BLOB_SCALE ? Types.BLOB : Types.BINARY;
    }

    public boolean isUuid() {
        return type == DataType.VARCHAR && scale == UUID_SCALE;
    }

    /** @return the name of the declaration; a UUID, CHAR or CLOB column stays Types.VARCHAR, which it is read as */
    public String getSqlName() {
        if (type == DataType.VARCHAR) {
            return switch (scale) {
                case UUID_SCALE -> "UUID";
                case CHAR_SCALE -> "CHAR";
                case CLOB_SCALE -> "CLOB";
                default -> "VARCHAR";
            };
        }
        return switch (getJdbcType()) {
            case Types.BINARY -> "BINARY";
            case Types.BLOB -> "BLOB";
            default -> type.getSqlName();
        };
    }

    public ColumnDefinition withPrimaryKey(boolean pk) {
        return new ColumnDefinition(name, type, !pk && nullable, pk, autoIncrement, pk || unique, defaultLiteral, length, precision, scale);
    }

    public ColumnDefinition withUnique(boolean u) {
        return new ColumnDefinition(name, type, nullable, primaryKey, autoIncrement, u || primaryKey, defaultLiteral, length, precision, scale);
    }
}

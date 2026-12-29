package com.seon.seonsql.type;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;

public enum DataType {
    INT(1, Types.INTEGER, "INTEGER", Integer.class.getName(), 10),
    BIGINT(2, Types.BIGINT, "BIGINT", Long.class.getName(), 19),
    DOUBLE(3, Types.DOUBLE, "DOUBLE", Double.class.getName(), 17),
    DECIMAL(4, Types.DECIMAL, "DECIMAL", BigDecimal.class.getName(), 38),
    BOOLEAN(5, Types.BOOLEAN, "BOOLEAN", Boolean.class.getName(), 5),
    VARCHAR(6, Types.VARCHAR, "VARCHAR", String.class.getName(), 65535),
    TIMESTAMP(7, Types.TIMESTAMP, "TIMESTAMP", Timestamp.class.getName(), 29),
    DATE(8, Types.DATE, "DATE", Date.class.getName(), 10),
    TIME(9, Types.TIME, "TIME", Time.class.getName(), 15),
    /** Bytes of any length, for which a UUID may be given as text too. */
    BINARY(10, Types.VARBINARY, "VARBINARY", byte[].class.getName(), 65535);

    private final byte code;
    private final int jdbcType;
    private final String sqlName;
    private final String javaClassName;
    private final int displaySize;

    DataType(int code, int jdbcType, String sqlName, String javaClassName, int displaySize) {
        this.code = (byte) code;
        this.jdbcType = jdbcType;
        this.sqlName = sqlName;
        this.javaClassName = javaClassName;
        this.displaySize = displaySize;
    }

    public byte getCode() {
        return code;
    }

    public int getJdbcType() {
        return jdbcType;
    }

    public String getSqlName() {
        return sqlName;
    }

    public String getJavaClassName() {
        return javaClassName;
    }

    public int getDisplaySize() {
        return displaySize;
    }

    public boolean isNumeric() {
        return this == INT || this == BIGINT || this == DOUBLE || this == DECIMAL;
    }

    public static DataType fromCode(byte code) {
        for (DataType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Unknown DataType code: " + code);
    }

    public static DataType fromSqlName(String raw) {
        String upper = raw.trim().toUpperCase();
        return switch (upper) {
            case "INT", "INTEGER", "TINYINT", "SMALLINT", "MEDIUMINT", "SERIAL", "INT4", "INT2" -> INT;
            case "BIGINT", "BIGSERIAL", "INT8", "LONG" -> BIGINT;
            case "DOUBLE", "DOUBLE PRECISION", "FLOAT", "FLOAT4", "FLOAT8", "REAL" -> DOUBLE;
            case "DECIMAL", "NUMERIC", "DEC", "NUMBER" -> DECIMAL;
            case "BOOLEAN", "BOOL", "BIT" -> BOOLEAN;
            case "VARCHAR", "CHARACTER VARYING", "NVARCHAR", "CHAR", "CHARACTER", "NCHAR", "TEXT", "CLOB", "UUID", "ENUM", "STRING" -> VARCHAR;
            case "BINARY", "VARBINARY", "BINARY VARYING", "BYTEA", "BLOB", "BINARY LARGE OBJECT" -> BINARY;
            case "TIMESTAMP", "TIMESTAMP WITHOUT TIME ZONE", "TIMESTAMP WITH TIME ZONE", "DATETIME", "TIMESTAMPTZ" -> TIMESTAMP;
            case "DATE" -> DATE;
            case "TIME", "TIME WITHOUT TIME ZONE" -> TIME;
            default -> throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unsupported data type: " + raw);
        };
    }
}

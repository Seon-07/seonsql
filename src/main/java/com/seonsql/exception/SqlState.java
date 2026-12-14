package com.seonsql.exception;

public enum SqlState {
    INTERNAL_ERROR("HY000", "Internal storage engine error"),
    SYNTAX_ERROR("42000", "SQL syntax error"),
    TABLE_NOT_FOUND("42P01", "Table not found"),
    DUPLICATE_TABLE("42P07", "Duplicate table"),
    DUPLICATE_COLUMN("42701", "Duplicate column"),
    COLUMN_NOT_FOUND("42703", "Column not found"),
    INDEX_NOT_FOUND("42704", "Index not found"),
    DUPLICATE_INDEX("42P07", "Duplicate index"),
    UNIQUE_VIOLATION("23505", "Unique constraint violation"),
    NOT_NULL_VIOLATION("23502", "Not null constraint violation"),
    FOREIGN_KEY_VIOLATION("23503", "Foreign key constraint violation"),
    DATA_TYPE_MISMATCH("22P02", "Invalid input syntax for type"),
    NUMERIC_OUT_OF_RANGE("22003", "Numeric value out of range"),
    INVALID_COLUMN_INDEX("07009", "Invalid column index"),
    CONNECTION_CLOSED("08003", "Connection is closed"),
    INVALID_AUTHORIZATION("28000", "Invalid or missing license key"),
    INVALID_TRANSACTION_STATE("25000", "Invalid transaction state"),
    UNSUPPORTED_FEATURE("0A000", "Feature not supported");

    private final String code;
    private final String defaultMessage;

    SqlState(String code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public String getCode() {
        return code;
    }

    public String getDefaultMessage() {
        return defaultMessage;
    }
}

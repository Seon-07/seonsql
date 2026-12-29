package com.seon.seonsql.exception;

public enum SqlState {
    INTERNAL_ERROR("HY000", "Internal storage engine error"),
    SYNTAX_ERROR("42000", "SQL syntax error"),
    TABLE_NOT_FOUND("42P01", "Table not found"),
    DUPLICATE_TABLE("42P07", "Duplicate table"),
    DUPLICATE_COLUMN("42701", "Duplicate column"),
    COLUMN_NOT_FOUND("42703", "Column not found"),
    AMBIGUOUS_COLUMN("42702", "Ambiguous column"),
    INDEX_NOT_FOUND("42704", "Index not found"),
    UNDEFINED_OBJECT("42704", "Undefined object"),
    DUPLICATE_INDEX("42P07", "Duplicate index"),
    CARDINALITY_VIOLATION("21000", "Cardinality violation"),
    UNIQUE_VIOLATION("23505", "Unique constraint violation"),
    NOT_NULL_VIOLATION("23502", "Not null constraint violation"),
    FOREIGN_KEY_VIOLATION("23503", "Foreign key constraint violation"),
    CHECK_VIOLATION("23514", "Check constraint violation"),
    DATA_TYPE_MISMATCH("22P02", "Invalid input syntax for type"),
    NUMERIC_OUT_OF_RANGE("22003", "Numeric value out of range"),
    VALUE_TOO_LONG("22001", "Value too long for type"),
    SUBSTRING_ERROR("22011", "Substring error"),
    DIVISION_BY_ZERO("22012", "Division by zero"),
    INVALID_CAST("22018", "Invalid character value for cast"),
    DEPENDENT_OBJECTS_EXIST("2BP01", "Dependent objects still exist"),
    GROUPING_ERROR("42803", "Grouping error"),
    INVALID_TABLE_DEFINITION("42P16", "Invalid table definition"),
    INVALID_FOREIGN_KEY("42830", "Invalid foreign key"),
    DUPLICATE_OBJECT("42710", "Duplicate object"),
    INVALID_COLUMN_INDEX("07009", "Invalid column index"),
    CONNECTION_CLOSED("08003", "Connection is closed"),
    UNABLE_TO_CONNECT("08001", "Unable to establish connection"),
    CONNECTION_REJECTED("08004", "Server rejected the connection"),
    CONNECTION_FAILURE("08006", "Connection failure"),
    PROTOCOL_VIOLATION("08P01", "Protocol violation"),
    OBJECT_CLOSED("HY010", "Object is closed"),
    NULL_ARGUMENT("HY009", "Invalid use of null pointer"),
    INVALID_ARGUMENT("HY024", "Invalid argument value"),
    WRONG_STATEMENT_TYPE("07000", "Statement type not allowed for this method"),
    INVALID_AUTHORIZATION("28000", "Invalid or missing license key"),
    INVALID_PASSWORD("28P01", "Invalid password"),
    INVALID_TRANSACTION_STATE("25000", "Invalid transaction state"),
    INVALID_SAVEPOINT("3B001", "Savepoint does not exist"),
    SERIALIZATION_FAILURE("40001", "Could not serialize access due to concurrent update"),
    DEADLOCK_DETECTED("40P01", "Deadlock detected"),
    LOCK_TIMEOUT("55P03", "Lock wait timeout"),
    OBJECT_NOT_IN_PREREQUISITE_STATE("55000", "Object not in prerequisite state"),
    DATABASE_IN_USE("55006", "Database is in use"),
    QUERY_CANCELED("57014", "Statement cancelled"),
    OUT_OF_MEMORY("53200", "Out of memory"),
    PROGRAM_LIMIT_EXCEEDED("54000", "Program limit exceeded"),
    STATEMENT_TOO_COMPLEX("54001", "Statement too complex"),
    DATABASE_POISONED("58030", "Database must be reopened after a storage failure"),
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

package com.seon.seonsql.engine;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.Collections;
import java.util.List;

public final class QueryResult {
    public record ResultColumn(String tableName, String columnName, String label, DataType type, boolean nullable) {
    }

    private final boolean resultSet;
    private final List<ResultColumn> columns;
    private final List<Value[]> rows;
    private final int updateCount;
    private final List<Value> generatedKeys;

    private QueryResult(
            boolean resultSet,
            List<ResultColumn> columns,
            List<Value[]> rows,
            int updateCount,
            List<Value> generatedKeys
    ) {
        this.resultSet = resultSet;
        this.columns = columns;
        this.rows = rows;
        this.updateCount = updateCount;
        this.generatedKeys = generatedKeys;
    }

    public static QueryResult ofResultSet(List<ResultColumn> columns, List<Value[]> rows) {
        return new QueryResult(true, columns, rows, -1, Collections.emptyList());
    }

    public static QueryResult ofUpdate(int updateCount) {
        return new QueryResult(false, Collections.emptyList(), Collections.emptyList(), updateCount, Collections.emptyList());
    }

    public static QueryResult ofUpdate(int updateCount, List<Value> generatedKeys) {
        return new QueryResult(false, Collections.emptyList(), Collections.emptyList(), updateCount, generatedKeys);
    }

    public boolean isResultSet() {
        return resultSet;
    }

    public List<ResultColumn> getColumns() {
        return columns;
    }

    public List<Value[]> getRows() {
        return rows;
    }

    public int getUpdateCount() {
        return updateCount;
    }

    public List<Value> getGeneratedKeys() {
        return generatedKeys;
    }
}

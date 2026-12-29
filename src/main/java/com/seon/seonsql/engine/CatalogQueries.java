package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Catalog reads behind java.sql.DatabaseMetaData, shared by embedded and remote sessions. */
public final class CatalogQueries {
    /** The order is part of the remote protocol; only append. */
    public enum Kind {
        /** Table name pattern, then any number of table types (none means all). */
        TABLES(1),
        /** Table name pattern, column name pattern. */
        COLUMNS(2),
        /** Table. */
        PRIMARY_KEYS(1),
        /** Table, "true" for unique indexes only. */
        INDEX_INFO(2),
        /** Referencing table. */
        IMPORTED_KEYS(1),
        /** Referenced table. */
        EXPORTED_KEYS(1),
        /** Referenced table, referencing table. */
        CROSS_REFERENCE(2),
        /** Table. */
        BEST_ROW_IDENTIFIER(1);

        private final int requiredArgs;

        Kind(int requiredArgs) {
            this.requiredArgs = requiredArgs;
        }
    }

    private CatalogQueries() {
    }

    /**
     * @param tables schema to answer from, by lower-case name; never the live catalog, which a writer may change
     * @param args as listed on each Kind; a null pattern matches everything, a null table nothing
     * @throws SeonSqlException HY024 when an argument is missing
     */
    public static QueryResult run(SeonDatabase db, Map<String, TableMetadata> tables, Kind kind, List<String> args) {
        if (args.size() < kind.requiredArgs) {
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT, kind + " needs " + kind.requiredArgs + " arguments, got " + args.size());
        }
        String first = args.get(0);
        return switch (kind) {
            case TABLES -> tables(tables, first, args.subList(1, args.size()));
            case COLUMNS -> columns(tables, first, args.get(1));
            case PRIMARY_KEYS -> primaryKeys(tables, first);
            case INDEX_INFO -> indexInfo(db, tables, first, Boolean.parseBoolean(args.get(1)));
            case IMPORTED_KEYS -> foreignKeys(db, tables, parent -> true, child -> child.equalsIgnoreCase(first));
            case EXPORTED_KEYS -> foreignKeys(db, tables, parent -> parent.equalsIgnoreCase(first), child -> true);
            case CROSS_REFERENCE -> foreignKeys(db, tables, parent -> parent.equalsIgnoreCase(first), child -> child.equalsIgnoreCase(args.get(1)));
            case BEST_ROW_IDENTIFIER -> bestRowIdentifier(tables, first);
        };
    }

    /** Case-insensitive JDBC name pattern with % and _; a backslash makes the next character literal. */
    public static boolean matchesPattern(String name, String pattern) {
        return pattern == null || ExprEvaluator.matchesCompiled(name, ExprEvaluator.compileLike(pattern, '\\'), true);
    }

    private static QueryResult tables(Map<String, TableMetadata> tables, String namePattern, List<String> types) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("TABLE_TYPE", DataType.VARCHAR),
                col("REMARKS", DataType.VARCHAR),
                col("TYPE_CAT", DataType.VARCHAR),
                col("TYPE_SCHEM", DataType.VARCHAR),
                col("TYPE_NAME", DataType.VARCHAR),
                col("SELF_REFERENCING_COL_NAME", DataType.VARCHAR),
                col("REF_GENERATION", DataType.VARCHAR)
        );
        List<Value[]> rows = new ArrayList<>();
        if (types.isEmpty() || types.stream().anyMatch("TABLE"::equalsIgnoreCase)) {
            for (TableMetadata meta : tables.values()) {
                if (matchesPattern(meta.getTableName(), namePattern)) {
                    rows.add(new Value[]{
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            identifier(meta.getTableName()),
                            Value.ofVarchar("TABLE"),
                            Value.ofVarchar(""),
                            Value.NULL,
                            Value.NULL,
                            Value.NULL,
                            Value.NULL,
                            Value.NULL
                    });
                }
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private static QueryResult columns(Map<String, TableMetadata> tables, String tablePattern, String columnPattern) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("TYPE_NAME", DataType.VARCHAR),
                col("COLUMN_SIZE", DataType.INT),
                col("BUFFER_LENGTH", DataType.INT),
                col("DECIMAL_DIGITS", DataType.INT),
                col("NUM_PREC_RADIX", DataType.INT),
                col("NULLABLE", DataType.INT),
                col("REMARKS", DataType.VARCHAR),
                col("COLUMN_DEF", DataType.VARCHAR),
                col("SQL_DATA_TYPE", DataType.INT),
                col("SQL_DATETIME_SUB", DataType.INT),
                col("CHAR_OCTET_LENGTH", DataType.INT),
                col("ORDINAL_POSITION", DataType.INT),
                col("IS_NULLABLE", DataType.VARCHAR),
                col("SCOPE_CATALOG", DataType.VARCHAR),
                col("SCOPE_SCHEMA", DataType.VARCHAR),
                col("SCOPE_TABLE", DataType.VARCHAR),
                col("SOURCE_DATA_TYPE", DataType.INT),
                col("IS_AUTOINCREMENT", DataType.VARCHAR),
                col("IS_GENERATEDCOLUMN", DataType.VARCHAR)
        );
        List<Value[]> rows = new ArrayList<>();
        for (TableMetadata meta : tables.values()) {
            if (!matchesPattern(meta.getTableName(), tablePattern)) {
                continue;
            }
            List<ColumnDefinition> colDefs = meta.getColumns();
            for (int i = 0; i < colDefs.size(); i++) {
                ColumnDefinition cd = colDefs.get(i);
                if (!matchesPattern(cd.getName(), columnPattern)) {
                    continue;
                }
                rows.add(new Value[]{
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        identifier(meta.getTableName()),
                        identifier(cd.getName()),
                        Value.ofInt(cd.getJdbcType()),
                        Value.ofVarchar(cd.getSqlName()),
                        Value.ofInt(columnSize(cd)),
                        Value.ofInt(0),
                        Value.ofInt(decimalDigits(cd)),
                        Value.ofInt(10),
                        Value.ofInt(cd.isNullable() ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls),
                        Value.ofVarchar(""),
                        cd.getDefaultLiteral() == null ? Value.NULL : Value.ofVarchar(cd.getDefaultLiteral()),
                        Value.ofInt(0),
                        Value.ofInt(0),
                        Value.ofInt(columnSize(cd)),
                        Value.ofInt(i + 1),
                        Value.ofVarchar(cd.isNullable() ? "YES" : "NO"),
                        Value.NULL,
                        Value.NULL,
                        Value.NULL,
                        Value.NULL,
                        Value.ofVarchar(cd.isAutoIncrement() ? "YES" : "NO"),
                        Value.ofVarchar("NO")
                });
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private static int columnSize(ColumnDefinition cd) {
        // the parser also keeps the (n) of INT(11) or TIMESTAMP(6) as a precision
        if (cd.getType() == DataType.DECIMAL && cd.getPrecision() > 0) {
            return cd.getPrecision();
        }
        if (cd.getType() == DataType.TIME) {
            return cd.getScale() == 0 ? 8 : 9 + cd.getScale();
        }
        if (cd.isUuid()) {
            return 36;
        }
        return cd.getLength() > 0 ? cd.getLength() : cd.getType().getDisplaySize();
    }

    private static int decimalDigits(ColumnDefinition cd) {
        return cd.getType() == DataType.BINARY || cd.getType() == DataType.VARCHAR ? 0 : cd.getScale();
    }

    private static QueryResult primaryKeys(Map<String, TableMetadata> tables, String table) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("KEY_SEQ", DataType.INT),
                col("PK_NAME", DataType.VARCHAR)
        );
        List<Value[]> rows = new ArrayList<>();
        TableMetadata meta = table == null ? null : tables.get(table.toLowerCase());
        if (meta != null) {
            List<String> pkCols = meta.getPrimaryKeyColumns();
            for (int i = 0; i < pkCols.size(); i++) {
                rows.add(new Value[]{
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        identifier(meta.getTableName()),
                        identifier(pkCols.get(i)),
                        Value.ofInt(i + 1),
                        Value.ofVarchar("PK_" + meta.getTableName())
                });
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private static QueryResult indexInfo(SeonDatabase db, Map<String, TableMetadata> tables, String table, boolean uniqueOnly) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("NON_UNIQUE", DataType.BOOLEAN),
                col("INDEX_QUALIFIER", DataType.VARCHAR),
                col("INDEX_NAME", DataType.VARCHAR),
                col("TYPE", DataType.INT),
                col("ORDINAL_POSITION", DataType.INT),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("ASC_OR_DESC", DataType.VARCHAR),
                col("CARDINALITY", DataType.BIGINT),
                col("PAGES", DataType.BIGINT),
                col("FILTER_CONDITION", DataType.VARCHAR)
        );
        List<Value[]> rows = new ArrayList<>();
        TableMetadata meta = table == null ? null : tables.get(table.toLowerCase());
        if (meta != null) {
            for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
                if (uniqueOnly && !def.isUnique()) {
                    continue;
                }
                List<String> idxCols = def.getColumns();
                for (int i = 0; i < idxCols.size(); i++) {
                    rows.add(new Value[]{
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            identifier(meta.getTableName()),
                            Value.ofBoolean(!def.isUnique()),
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar(def.getName()),
                            Value.ofInt(DatabaseMetaData.tableIndexOther),
                            Value.ofInt(i + 1),
                            identifier(idxCols.get(i)),
                            Value.ofVarchar("A"),
                            Value.ofBigInt(0L),
                            Value.ofBigInt(0L),
                            Value.NULL
                    });
                }
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private static QueryResult foreignKeys(SeonDatabase db, Map<String, TableMetadata> tables, Predicate<String> parentName,
            Predicate<String> childName) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("PKTABLE_CAT", DataType.VARCHAR),
                col("PKTABLE_SCHEM", DataType.VARCHAR),
                col("PKTABLE_NAME", DataType.VARCHAR),
                col("PKCOLUMN_NAME", DataType.VARCHAR),
                col("FKTABLE_CAT", DataType.VARCHAR),
                col("FKTABLE_SCHEM", DataType.VARCHAR),
                col("FKTABLE_NAME", DataType.VARCHAR),
                col("FKCOLUMN_NAME", DataType.VARCHAR),
                col("KEY_SEQ", DataType.INT),
                col("UPDATE_RULE", DataType.INT),
                col("DELETE_RULE", DataType.INT),
                col("FK_NAME", DataType.VARCHAR),
                col("PK_NAME", DataType.VARCHAR),
                col("DEFERRABILITY", DataType.INT)
        );
        List<TableMetadata> children = new ArrayList<>(tables.values());
        children.removeIf(child -> !childName.test(child.getTableName()));
        children.sort(Comparator.comparing(TableMetadata::getTableName));
        List<Value[]> rows = new ArrayList<>();
        for (TableMetadata child : children) {
            for (ForeignKeyDefinition fk : child.getForeignKeys()) {
                if (!parentName.test(fk.getReferencedTable())) {
                    continue;
                }
                String pkTable = fk.getReferencedTable();
                List<String> pkColumns = fk.getReferencedColumns();
                String pkName = "PK_" + pkTable;
                // a foreign key may be declared before its parent table exists
                TableMetadata parent = tables.get(pkTable.toLowerCase());
                if (parent != null) {
                    pkTable = parent.getTableName();
                    pkColumns = fk.referencedColumnsIn(parent);
                    List<String> target = pkColumns;
                    pkName = db.collectEffectiveIndexes(parent).stream()
                            .filter(def -> def.isUnique() && def.hasExactly(target))
                            .map(IndexDefinition::constraintName)
                            .findFirst()
                            .orElse("PK_" + pkTable);
                }
                for (int i = 0; i < fk.getColumnNames().size(); i++) {
                    rows.add(new Value[]{
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            identifier(pkTable),
                            identifier(i < pkColumns.size() ? pkColumns.get(i) : ""),
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            identifier(child.getTableName()),
                            identifier(fk.getColumnNames().get(i)),
                            Value.ofInt(i + 1),
                            Value.ofInt(ruleCode(fk.getOnUpdate())),
                            Value.ofInt(ruleCode(fk.getOnDelete())),
                            Value.ofVarchar(fk.nameIn(child.getTableName())),
                            Value.ofVarchar(pkName),
                            Value.ofInt(DatabaseMetaData.importedKeyNotDeferrable)
                    });
                }
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    private static int ruleCode(ForeignKeyDefinition.Action action) {
        return switch (action) {
            case NO_ACTION -> DatabaseMetaData.importedKeyNoAction;
            case RESTRICT -> DatabaseMetaData.importedKeyRestrict;
            case CASCADE -> DatabaseMetaData.importedKeyCascade;
            case SET_NULL -> DatabaseMetaData.importedKeySetNull;
            case SET_DEFAULT -> DatabaseMetaData.importedKeySetDefault;
        };
    }

    private static QueryResult bestRowIdentifier(Map<String, TableMetadata> tables, String table) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("SCOPE", DataType.INT),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("TYPE_NAME", DataType.VARCHAR),
                col("COLUMN_SIZE", DataType.INT),
                col("BUFFER_LENGTH", DataType.INT),
                col("DECIMAL_DIGITS", DataType.INT),
                col("PSEUDO_COLUMN", DataType.INT)
        );
        List<Value[]> rows = new ArrayList<>();
        TableMetadata meta = table == null ? null : tables.get(table.toLowerCase());
        if (meta != null) {
            for (String pkCol : meta.getPrimaryKeyColumns()) {
                ColumnDefinition cd = meta.getColumn(pkCol);
                rows.add(new Value[]{
                        Value.ofInt(DatabaseMetaData.bestRowSession),
                        identifier(cd.getName()),
                        Value.ofInt(cd.getJdbcType()),
                        Value.ofVarchar(cd.getSqlName()),
                        Value.ofInt(columnSize(cd)),
                        Value.ofInt(0),
                        Value.ofInt(decimalDigits(cd)),
                        Value.ofInt(DatabaseMetaData.bestRowNotPseudo)
                });
            }
        }
        return QueryResult.ofResultSet(cols, rows);
    }

    /** @return a table or column name in the case that DatabaseMetaData.storesLowerCaseIdentifiers promises */
    private static Value identifier(String declared) {
        return Value.ofVarchar(declared.toLowerCase());
    }

    private static QueryResult.ResultColumn col(String name, DataType type) {
        return new QueryResult.ResultColumn("", name, name, type, true);
    }
}

package com.seonsql.jdbc;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.catalog.ForeignKeyDefinition;
import com.seonsql.catalog.IndexDefinition;
import com.seonsql.catalog.TableMetadata;
import com.seonsql.engine.QueryResult;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.type.DataType;
import com.seonsql.type.Value;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

public final class SeonDatabaseMetaData implements DatabaseMetaData {
    private final SeonConnection connection;

    public SeonDatabaseMetaData(SeonConnection connection) {
        this.connection = connection;
    }

    @Override
    public String getDatabaseProductName() {
        return connection.isH2CompatMode() ? "H2" : "SeonSQL";
    }

    @Override
    public String getDatabaseProductVersion() {
        return connection.isH2CompatMode() ? "2.2.224" : "1.0.0";
    }

    @Override
    public int getDatabaseMajorVersion() {
        return connection.isH2CompatMode() ? 2 : 1;
    }

    @Override
    public int getDatabaseMinorVersion() {
        return connection.isH2CompatMode() ? 2 : 0;
    }

    @Override
    public String getDriverName() {
        return "SeonSQL Embedded JDBC Driver";
    }

    @Override
    public String getDriverVersion() {
        return "1.0.0";
    }

    @Override
    public int getDriverMajorVersion() {
        return 1;
    }

    @Override
    public int getDriverMinorVersion() {
        return 0;
    }

    @Override
    public int getJDBCMajorVersion() {
        return 4;
    }

    @Override
    public int getJDBCMinorVersion() {
        return 3;
    }

    @Override
    public String getURL() {
        return connection.getUrl();
    }

    @Override
    public String getUserName() {
        return "seon";
    }

    @Override
    public Connection getConnection() {
        return connection;
    }

    @Override
    public ResultSet getTables(String catalog, String schemaPattern, String tableNamePattern, String[] types)
            throws SQLException {
        return catalogQuery(() -> tables(tableNamePattern, types));
    }

    @Override
    public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern)
            throws SQLException {
        return catalogQuery(() -> columns(tableNamePattern, columnNamePattern));
    }

    @Override
    public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(() -> primaryKeys(table));
    }

    @Override
    public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique, boolean approximate)
            throws SQLException {
        return catalogQuery(() -> indexInfo(table, unique));
    }

    @Override
    public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(() -> importedKeys(table));
    }

    /** @throws SQLException 08003 on a closed connection; engine failures keep their SQLSTATE */
    private ResultSet catalogQuery(Supplier<ResultSet> query) throws SQLException {
        connection.ensureOpen();
        try {
            return query.get();
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    private ResultSet tables(String tableNamePattern, String[] types) {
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
        boolean includeTable = types == null || types.length == 0;
        if (!includeTable) {
            for (String t : types) {
                if ("TABLE".equalsIgnoreCase(t)) {
                    includeTable = true;
                    break;
                }
            }
        }
        List<Value[]> rows = new ArrayList<>();
        if (includeTable) {
            for (TableMetadata meta : connection.getDatabase().getCatalog().getAllTables()) {
                if (matchesPattern(meta.getTableName(), tableNamePattern)) {
                    rows.add(new Value[]{
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar(meta.getTableName()),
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
        return new SeonResultSet(null, cols, rows);
    }

    private ResultSet columns(String tableNamePattern, String columnNamePattern) {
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
        for (TableMetadata meta : connection.getDatabase().getCatalog().getAllTables()) {
            if (!matchesPattern(meta.getTableName(), tableNamePattern)) {
                continue;
            }
            List<ColumnDefinition> colDefs = meta.getColumns();
            for (int i = 0; i < colDefs.size(); i++) {
                ColumnDefinition cd = colDefs.get(i);
                if (!matchesPattern(cd.getName(), columnNamePattern)) {
                    continue;
                }
                int colSize = cd.getLength() > 0 ? cd.getLength() : cd.getType().getDisplaySize();
                rows.add(new Value[]{
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar(meta.getTableName()),
                        Value.ofVarchar(cd.getName()),
                        Value.ofInt(cd.getType().getJdbcType()),
                        Value.ofVarchar(cd.getType().getSqlName()),
                        Value.ofInt(colSize),
                        Value.ofInt(0),
                        Value.ofInt(cd.getScale()),
                        Value.ofInt(10),
                        Value.ofInt(cd.isNullable() ? columnNullable : columnNoNulls),
                        Value.ofVarchar(""),
                        cd.getDefaultLiteral() == null ? Value.NULL : Value.ofVarchar(cd.getDefaultLiteral()),
                        Value.ofInt(0),
                        Value.ofInt(0),
                        Value.ofInt(colSize),
                        Value.ofInt(i + 1),
                        Value.ofVarchar(cd.isNullable() ? "YES" : "NO"),
                        Value.NULL,
                        Value.NULL,
                        Value.NULL,
                        Value.NULL,
                        Value.ofVarchar(cd.isAutoIncrement() ? "YES" : "NO"),
                        Value.ofVarchar(cd.isAutoIncrement() ? "YES" : "NO")
                });
            }
        }
        return new SeonResultSet(null, cols, rows);
    }

    private ResultSet primaryKeys(String table) {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("KEY_SEQ", DataType.INT),
                col("PK_NAME", DataType.VARCHAR)
        );
        List<Value[]> rows = new ArrayList<>();
        if (table != null && connection.getDatabase().getCatalog().hasTable(table)) {
            TableMetadata meta = connection.getDatabase().getCatalog().getTable(table);
            List<String> pkCols = meta.getPrimaryKeyColumns();
            for (int i = 0; i < pkCols.size(); i++) {
                rows.add(new Value[]{
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar(meta.getTableName()),
                        Value.ofVarchar(pkCols.get(i)),
                        Value.ofInt(i + 1),
                        Value.ofVarchar("PK_" + meta.getTableName())
                });
            }
        }
        return new SeonResultSet(null, cols, rows);
    }

    private ResultSet indexInfo(String table, boolean unique) {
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
        if (table != null && connection.getDatabase().getCatalog().hasTable(table)) {
            TableMetadata meta = connection.getDatabase().getCatalog().getTable(table);
            for (IndexDefinition def : connection.getDatabase().collectEffectiveIndexes(meta)) {
                if (unique && !def.isUnique()) {
                    continue;
                }
                List<String> idxCols = def.getColumns();
                for (int i = 0; i < idxCols.size(); i++) {
                    rows.add(new Value[]{
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar(meta.getTableName()),
                            Value.ofBoolean(!def.isUnique()),
                            Value.ofVarchar("PUBLIC"),
                            Value.ofVarchar(def.getName()),
                            Value.ofInt(tableIndexOther),
                            Value.ofInt(i + 1),
                            Value.ofVarchar(idxCols.get(i)),
                            Value.ofVarchar("A"),
                            Value.ofBigInt(0L),
                            Value.ofBigInt(0L),
                            Value.NULL
                    });
                }
            }
        }
        return new SeonResultSet(null, cols, rows);
    }

    @Override
    public ResultSet getSchemas() {
        List<QueryResult.ResultColumn> cols = List.of(col("TABLE_SCHEM", DataType.VARCHAR), col("TABLE_CATALOG", DataType.VARCHAR));
        return new SeonResultSet(null, cols, Collections.singletonList(new Value[]{Value.ofVarchar("PUBLIC"), Value.ofVarchar("PUBLIC")}));
    }

    @Override
    public ResultSet getSchemas(String catalog, String schemaPattern) {
        return getSchemas();
    }

    @Override
    public ResultSet getCatalogs() {
        List<QueryResult.ResultColumn> cols = List.of(col("TABLE_CAT", DataType.VARCHAR));
        return new SeonResultSet(null, cols, Collections.singletonList(new Value[]{Value.ofVarchar("PUBLIC")}));
    }

    @Override
    public ResultSet getTableTypes() {
        List<QueryResult.ResultColumn> cols = List.of(col("TABLE_TYPE", DataType.VARCHAR));
        return new SeonResultSet(null, cols, Collections.singletonList(new Value[]{Value.ofVarchar("TABLE")}));
    }

    @Override
    public ResultSet getTypeInfo() {
        List<QueryResult.ResultColumn> cols = List.of(
                col("TYPE_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("PRECISION", DataType.INT),
                col("NULLABLE", DataType.INT)
        );
        List<Value[]> rows = new ArrayList<>();
        for (DataType dt : DataType.values()) {
            rows.add(new Value[]{
                    Value.ofVarchar(dt.getSqlName()),
                    Value.ofInt(dt.getJdbcType()),
                    Value.ofInt(dt.getDisplaySize()),
                    Value.ofInt(typeNullable)
            });
        }
        return new SeonResultSet(null, cols, rows);
    }

    private QueryResult.ResultColumn col(String name, DataType type) {
        return new QueryResult.ResultColumn("", name, name, type, true);
    }

    private boolean matchesPattern(String value, String pattern) {
        if (pattern == null || "%".equals(pattern)) {
            return true;
        }
        String regex = "^" + pattern.replace(".", "\\.").replace("%", ".*").replace("_", ".") + "$";
        return value.toLowerCase().matches(regex.toLowerCase());
    }

    private ResultSet emptyResultSet() {
        return new SeonResultSet(null, Collections.emptyList(), Collections.emptyList());
    }

    @Override
    public boolean allProceduresAreCallable() {
        return false;
    }

    @Override
    public boolean allTablesAreSelectable() {
        return true;
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public boolean nullsAreSortedHigh() {
        return false;
    }

    @Override
    public boolean nullsAreSortedLow() {
        return true;
    }

    @Override
    public boolean nullsAreSortedAtStart() {
        return false;
    }

    @Override
    public boolean nullsAreSortedAtEnd() {
        return false;
    }

    @Override
    public boolean usesLocalFiles() {
        return !connection.getDatabase().isInMemory();
    }

    @Override
    public boolean usesLocalFilePerTable() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesUpperCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseIdentifiers() {
        return true;
    }

    @Override
    public boolean storesMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean storesUpperCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesMixedCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public String getIdentifierQuoteString() {
        return "\"";
    }

    @Override
    public String getSQLKeywords() {
        return "";
    }

    @Override
    public String getNumericFunctions() {
        return "ABS";
    }

    @Override
    public String getStringFunctions() {
        return "CONCAT,LENGTH,LOWER,SUBSTRING,TRIM,UPPER";
    }

    @Override
    public String getSystemFunctions() {
        return "COALESCE,NULLIF,VERSION";
    }

    @Override
    public String getTimeDateFunctions() {
        return "CURRENT_DATE,CURRENT_TIMESTAMP,NOW";
    }

    @Override
    public String getSearchStringEscape() {
        return "\\";
    }

    @Override
    public String getExtraNameCharacters() {
        return "";
    }

    @Override
    public boolean supportsAlterTableWithAddColumn() {
        return true;
    }

    @Override
    public boolean supportsAlterTableWithDropColumn() {
        return false;
    }

    @Override
    public boolean supportsColumnAliasing() {
        return true;
    }

    @Override
    public boolean nullPlusNonNullIsNull() {
        return true;
    }

    @Override
    public boolean supportsConvert() {
        return false;
    }

    @Override
    public boolean supportsConvert(int fromType, int toType) {
        return false;
    }

    @Override
    public boolean supportsTableCorrelationNames() {
        return true;
    }

    @Override
    public boolean supportsDifferentTableCorrelationNames() {
        return false;
    }

    @Override
    public boolean supportsExpressionsInOrderBy() {
        return true;
    }

    @Override
    public boolean supportsOrderByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupBy() {
        return true;
    }

    @Override
    public boolean supportsGroupByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupByBeyondSelect() {
        return true;
    }

    @Override
    public boolean supportsLikeEscapeClause() {
        return true;
    }

    @Override
    public boolean supportsMultipleResultSets() {
        return false;
    }

    @Override
    public boolean supportsMultipleTransactions() {
        return true;
    }

    @Override
    public boolean supportsNonNullableColumns() {
        return true;
    }

    @Override
    public boolean supportsMinimumSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsCoreSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsExtendedSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsANSI92EntryLevelSQL() {
        return true;
    }

    @Override
    public boolean supportsANSI92IntermediateSQL() {
        return false;
    }

    @Override
    public boolean supportsANSI92FullSQL() {
        return false;
    }

    @Override
    public boolean supportsIntegrityEnhancementFacility() {
        return true;
    }

    @Override
    public boolean supportsOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsFullOuterJoins() {
        return false;
    }

    @Override
    public boolean supportsLimitedOuterJoins() {
        return true;
    }

    @Override
    public String getSchemaTerm() {
        return "schema";
    }

    @Override
    public String getProcedureTerm() {
        return "procedure";
    }

    @Override
    public String getCatalogTerm() {
        return "catalog";
    }

    @Override
    public boolean isCatalogAtStart() {
        return true;
    }

    @Override
    public String getCatalogSeparator() {
        return ".";
    }

    @Override
    public boolean supportsSchemasInDataManipulation() {
        return true;
    }

    @Override
    public boolean supportsSchemasInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsSchemasInTableDefinitions() {
        return true;
    }

    @Override
    public boolean supportsSchemasInIndexDefinitions() {
        return true;
    }

    @Override
    public boolean supportsSchemasInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInDataManipulation() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsPositionedDelete() {
        return false;
    }

    @Override
    public boolean supportsPositionedUpdate() {
        return false;
    }

    @Override
    public boolean supportsSelectForUpdate() {
        return true;
    }

    @Override
    public boolean supportsStoredProcedures() {
        return false;
    }

    @Override
    public boolean supportsSubqueriesInComparisons() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInExists() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInIns() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInQuantifieds() {
        return false;
    }

    @Override
    public boolean supportsCorrelatedSubqueries() {
        return false;
    }

    @Override
    public boolean supportsUnion() {
        return false;
    }

    @Override
    public boolean supportsUnionAll() {
        return false;
    }

    @Override
    public boolean supportsOpenCursorsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenCursorsAcrossRollback() {
        return false;
    }

    @Override
    public boolean supportsOpenStatementsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossRollback() {
        return true;
    }

    @Override
    public int getMaxBinaryLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxCharLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxColumnNameLength() {
        return 128;
    }

    @Override
    public int getMaxColumnsInGroupBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInIndex() {
        return 0;
    }

    @Override
    public int getMaxColumnsInOrderBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInSelect() {
        return 0;
    }

    @Override
    public int getMaxColumnsInTable() {
        return 0;
    }

    @Override
    public int getMaxConnections() {
        return 0;
    }

    @Override
    public int getMaxCursorNameLength() {
        return 0;
    }

    @Override
    public int getMaxIndexLength() {
        return 0;
    }

    @Override
    public int getMaxSchemaNameLength() {
        return 128;
    }

    @Override
    public int getMaxProcedureNameLength() {
        return 0;
    }

    @Override
    public int getMaxCatalogNameLength() {
        return 128;
    }

    @Override
    public int getMaxRowSize() {
        return 0;
    }

    @Override
    public boolean doesMaxRowSizeIncludeBlobs() {
        return false;
    }

    @Override
    public int getMaxStatementLength() {
        return 0;
    }

    @Override
    public int getMaxStatements() {
        return 0;
    }

    @Override
    public int getMaxTableNameLength() {
        return 128;
    }

    @Override
    public int getMaxTablesInSelect() {
        return 0;
    }

    @Override
    public int getMaxUserNameLength() {
        return 128;
    }

    @Override
    public int getDefaultTransactionIsolation() {
        return Connection.TRANSACTION_READ_COMMITTED;
    }

    @Override
    public boolean supportsTransactions() {
        return true;
    }

    @Override
    public boolean supportsTransactionIsolationLevel(int level) {
        // READ_UNCOMMITTED is accepted and raised to READ_COMMITTED, see SeonConnection.setTransactionIsolation
        return level == Connection.TRANSACTION_READ_UNCOMMITTED || level == Connection.TRANSACTION_READ_COMMITTED;
    }

    @Override
    public boolean supportsDataDefinitionAndDataManipulationTransactions() {
        return true;
    }

    @Override
    public boolean supportsDataManipulationTransactionsOnly() {
        return false;
    }

    @Override
    public boolean dataDefinitionCausesTransactionCommit() {
        return false;
    }

    @Override
    public boolean dataDefinitionIgnoredInTransactions() {
        return false;
    }

    @Override
    public ResultSet getProcedures(String catalog, String schemaPattern, String procedureNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getProcedureColumns(String catalog, String schemaPattern, String procedureNamePattern, String columnNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getColumnPrivileges(String catalog, String schema, String table, String columnNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getTablePrivileges(String catalog, String schemaPattern, String tableNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope, boolean nullable) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getVersionColumns(String catalog, String schema, String table) {
        return emptyResultSet();
    }

    private ResultSet importedKeys(String table) {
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
        List<Value[]> rows = new ArrayList<>();
        if (table != null && connection.getDatabase().getCatalog().hasTable(table)) {
            TableMetadata meta = connection.getDatabase().getCatalog().getTable(table);
            int seq = 0;
            for (ForeignKeyDefinition fk : meta.getForeignKeys()) {
                seq++;
                String fkName = (fk.getConstraintName() == null || fk.getConstraintName().isBlank())
                        ? "FK_" + meta.getTableName() + "_" + fk.getColumnName()
                        : fk.getConstraintName();
                rows.add(new Value[]{
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar(fk.getReferencedTable()),
                        Value.ofVarchar(fk.getReferencedColumn()),
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar("PUBLIC"),
                        Value.ofVarchar(meta.getTableName()),
                        Value.ofVarchar(fk.getColumnName()),
                        Value.ofInt(seq),
                        Value.ofInt(ruleCode(fk.getOnUpdate())),
                        Value.ofInt(ruleCode(fk.getOnDelete())),
                        Value.ofVarchar(fkName),
                        Value.ofVarchar("PK_" + fk.getReferencedTable()),
                        Value.ofInt(importedKeyNotDeferrable)
                });
            }
        }
        return new SeonResultSet(null, cols, rows);
    }

    @Override
    public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(this::emptyResultSet);
    }

    @Override
    public ResultSet getCrossReference(String parentCatalog, String parentSchema, String parentTable, String foreignCatalog, String foreignSchema, String foreignTable)
            throws SQLException {
        return catalogQuery(this::emptyResultSet);
    }

    @Override
    public boolean supportsResultSetType(int type) {
        return type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE;
    }

    @Override
    public boolean supportsResultSetConcurrency(int type, int concurrency) {
        return concurrency == ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public boolean ownUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean updatesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean deletesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean insertsAreDetected(int type) {
        return false;
    }

    @Override
    public boolean supportsBatchUpdates() {
        return true;
    }

    @Override
    public ResultSet getUDTs(String catalog, String schemaPattern, String typeNamePattern, int[] types) {
        return emptyResultSet();
    }

    @Override
    public boolean supportsSavepoints() {
        return false;
    }

    @Override
    public boolean supportsNamedParameters() {
        return false;
    }

    @Override
    public boolean supportsMultipleOpenResults() {
        return false;
    }

    @Override
    public boolean supportsGetGeneratedKeys() {
        return true;
    }

    @Override
    public ResultSet getSuperTypes(String catalog, String schemaPattern, String typeNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getSuperTables(String catalog, String schemaPattern, String tableNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getAttributes(String catalog, String schemaPattern, String typeNamePattern, String attributeNamePattern) {
        return emptyResultSet();
    }

    @Override
    public boolean supportsResultSetHoldability(int holdability) {
        return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getResultSetHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getSQLStateType() {
        return sqlStateSQL;
    }

    @Override
    public boolean locatorsUpdateCopy() {
        return false;
    }

    @Override
    public boolean supportsStatementPooling() {
        return false;
    }

    @Override
    public RowIdLifetime getRowIdLifetime() {
        return RowIdLifetime.ROWID_UNSUPPORTED;
    }

    @Override
    public boolean supportsStoredFunctionsUsingCallSyntax() {
        return true;
    }

    @Override
    public boolean autoCommitFailureClosesAllResultSets() {
        return false;
    }

    @Override
    public ResultSet getClientInfoProperties() {
        return emptyResultSet();
    }

    @Override
    public ResultSet getFunctions(String catalog, String schemaPattern, String functionNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getFunctionColumns(String catalog, String schemaPattern, String functionNamePattern, String columnNamePattern) {
        return emptyResultSet();
    }

    @Override
    public ResultSet getPseudoColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern) {
        return emptyResultSet();
    }

    @Override
    public boolean generatedKeyAlwaysReturned() {
        return true;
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

    private static int ruleCode(ForeignKeyDefinition.Action action) {
        return switch (action) {
            case NO_ACTION -> importedKeyNoAction;
            case RESTRICT -> importedKeyRestrict;
            case CASCADE -> importedKeyCascade;
            case SET_NULL -> importedKeySetNull;
            case SET_DEFAULT -> importedKeySetDefault;
        };
    }
}

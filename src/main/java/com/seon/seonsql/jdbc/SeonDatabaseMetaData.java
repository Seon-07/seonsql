package com.seon.seonsql.jdbc;

import com.seon.seonsql.engine.CatalogQueries;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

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
        return connection.isH2CompatMode() ? "2.2.224" : "3.3.0";
    }

    @Override
    public int getDatabaseMajorVersion() {
        return connection.isH2CompatMode() ? 2 : 3;
    }

    @Override
    public int getDatabaseMinorVersion() {
        return connection.isH2CompatMode() ? 2 : 3;
    }

    @Override
    public String getDriverName() {
        return "SeonSQL Embedded JDBC Driver";
    }

    @Override
    public String getDriverVersion() {
        return "3.3.0";
    }

    @Override
    public int getDriverMajorVersion() {
        return 3;
    }

    @Override
    public int getDriverMinorVersion() {
        return 3;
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
        List<String> args = new ArrayList<>();
        args.add(tableNamePattern);
        if (types != null) {
            args.addAll(Arrays.asList(types));
        }
        return catalogQuery(CatalogQueries.Kind.TABLES, args);
    }

    @Override
    public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern)
            throws SQLException {
        return catalogQuery(CatalogQueries.Kind.COLUMNS, Arrays.asList(tableNamePattern, columnNamePattern));
    }

    @Override
    public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(CatalogQueries.Kind.PRIMARY_KEYS, Collections.singletonList(table));
    }

    @Override
    public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique, boolean approximate)
            throws SQLException {
        return catalogQuery(CatalogQueries.Kind.INDEX_INFO, Arrays.asList(table, String.valueOf(unique)));
    }

    @Override
    public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(CatalogQueries.Kind.IMPORTED_KEYS, Collections.singletonList(table));
    }

    /** @throws SQLException 08003 on a closed connection; engine failures keep their SQLSTATE */
    private ResultSet catalogQuery(CatalogQueries.Kind kind, List<String> args) throws SQLException {
        QueryResult result = connection.metadata(kind, args);
        return new SeonResultSet(null, result.getColumns(), result.getRows());
    }

    @Override
    public ResultSet getSchemas() {
        return getSchemas(null, null);
    }

    @Override
    public ResultSet getSchemas(String catalog, String schemaPattern) {
        List<QueryResult.ResultColumn> cols = List.of(col("TABLE_SCHEM", DataType.VARCHAR), col("TABLE_CATALOG", DataType.VARCHAR));
        List<Value[]> rows = CatalogQueries.matchesPattern("PUBLIC", schemaPattern)
                ? Collections.singletonList(new Value[]{Value.ofVarchar("PUBLIC"), Value.ofVarchar("PUBLIC")})
                : List.of();
        return new SeonResultSet(null, cols, rows);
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
                col("LITERAL_PREFIX", DataType.VARCHAR),
                col("LITERAL_SUFFIX", DataType.VARCHAR),
                col("CREATE_PARAMS", DataType.VARCHAR),
                col("NULLABLE", DataType.INT),
                col("CASE_SENSITIVE", DataType.BOOLEAN),
                col("SEARCHABLE", DataType.INT),
                col("UNSIGNED_ATTRIBUTE", DataType.BOOLEAN),
                col("FIXED_PREC_SCALE", DataType.BOOLEAN),
                col("AUTO_INCREMENT", DataType.BOOLEAN),
                col("LOCAL_TYPE_NAME", DataType.VARCHAR),
                col("MINIMUM_SCALE", DataType.INT),
                col("MAXIMUM_SCALE", DataType.INT),
                col("SQL_DATA_TYPE", DataType.INT),
                col("SQL_DATETIME_SUB", DataType.INT),
                col("NUM_PREC_RADIX", DataType.INT)
        );
        DataType[] types = DataType.values();
        Arrays.sort(types, Comparator.comparingInt(DataType::getJdbcType));
        List<Value[]> rows = new ArrayList<>();
        for (DataType dt : types) {
            boolean isQuoted = dt == DataType.VARCHAR || dt == DataType.DATE || dt == DataType.TIMESTAMP || dt == DataType.TIME
                    || dt == DataType.BINARY;
            String createParams = switch (dt) {
                case DECIMAL -> "precision,scale";
                case VARCHAR, BINARY -> "length";
                case TIME -> "scale";
                default -> null;
            };
            rows.add(new Value[]{
                    Value.ofVarchar(dt.getSqlName()),
                    Value.ofInt(dt.getJdbcType()),
                    Value.ofInt(dt.getDisplaySize()),
                    Value.ofVarchar(dt == DataType.BINARY ? "X'" : isQuoted ? "'" : null),
                    Value.ofVarchar(isQuoted ? "'" : null),
                    Value.ofVarchar(createParams),
                    Value.ofInt(typeNullable),
                    Value.ofBoolean(dt == DataType.VARCHAR),
                    Value.ofInt(typeSearchable),
                    Value.ofBoolean(false),
                    Value.ofBoolean(false),
                    Value.ofBoolean(dt == DataType.INT || dt == DataType.BIGINT),
                    Value.NULL,
                    Value.ofInt(0),
                    Value.ofInt(dt == DataType.DECIMAL ? dt.getDisplaySize() : dt == DataType.TIME ? 6 : 0),
                    Value.ofInt(0),
                    Value.ofInt(0),
                    dt.isNumeric() ? Value.ofInt(10) : Value.NULL
            });
        }
        return new SeonResultSet(null, cols, rows);
    }

    private static QueryResult.ResultColumn col(String name, DataType type) {
        return new QueryResult.ResultColumn("", name, name, type, true);
    }

    private static ResultSet emptyResult(QueryResult.ResultColumn... cols) {
        return new SeonResultSet(null, List.of(cols), List.of());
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
        return !connection.isInMemory();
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
        return false;
    }

    @Override
    public boolean storesUpperCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean storesMixedCaseQuotedIdentifiers() {
        return false;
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
        return "ABS,ACOS,ASIN,ATAN,ATAN2,CEILING,COS,COT,DEGREES,EXP,FLOOR,LOG,LOG10,MOD,PI,POWER,RADIANS,ROUND,SIGN,SIN,SQRT,"
                + "TAN,TRUNCATE";
    }

    @Override
    public String getStringFunctions() {
        return "ASCII,CHAR,CONCAT,INSERT,LEFT,LENGTH,LOCATE,LOWER,LPAD,LTRIM,OVERLAY,REPEAT,REPLACE,RIGHT,RPAD,RTRIM,SPACE,"
                + "SUBSTRING,TRIM,UPPER";
    }

    @Override
    public String getSystemFunctions() {
        return "COALESCE,GREATEST,LEAST,NULLIF,VERSION";
    }

    @Override
    public String getTimeDateFunctions() {
        return "CURRENT_DATE,CURRENT_TIME,CURRENT_TIMESTAMP,DATEADD,DATEDIFF,DATE_TRUNC,EXTRACT,FORMATDATETIME,HOUR,MINUTE,MONTH,NOW,QUARTER,"
                + "SECOND,TIMESTAMPADD,TIMESTAMPDIFF,TO_CHAR,WEEK,YEAR";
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
        return true;
    }

    @Override
    public boolean supportsUnionAll() {
        return true;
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
        return level == Connection.TRANSACTION_READ_UNCOMMITTED
                || level == Connection.TRANSACTION_READ_COMMITTED
                || level == Connection.TRANSACTION_REPEATABLE_READ;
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
        return emptyResult(
                col("PROCEDURE_CAT", DataType.VARCHAR),
                col("PROCEDURE_SCHEM", DataType.VARCHAR),
                col("PROCEDURE_NAME", DataType.VARCHAR),
                col("RESERVED1", DataType.VARCHAR),
                col("RESERVED2", DataType.VARCHAR),
                col("RESERVED3", DataType.VARCHAR),
                col("REMARKS", DataType.VARCHAR),
                col("PROCEDURE_TYPE", DataType.INT),
                col("SPECIFIC_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getProcedureColumns(String catalog, String schemaPattern, String procedureNamePattern, String columnNamePattern) {
        return emptyResult(
                col("PROCEDURE_CAT", DataType.VARCHAR),
                col("PROCEDURE_SCHEM", DataType.VARCHAR),
                col("PROCEDURE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("COLUMN_TYPE", DataType.INT),
                col("DATA_TYPE", DataType.INT),
                col("TYPE_NAME", DataType.VARCHAR),
                col("PRECISION", DataType.INT),
                col("LENGTH", DataType.INT),
                col("SCALE", DataType.INT),
                col("RADIX", DataType.INT),
                col("NULLABLE", DataType.INT),
                col("REMARKS", DataType.VARCHAR),
                col("COLUMN_DEF", DataType.VARCHAR),
                col("SQL_DATA_TYPE", DataType.INT),
                col("SQL_DATETIME_SUB", DataType.INT),
                col("CHAR_OCTET_LENGTH", DataType.INT),
                col("ORDINAL_POSITION", DataType.INT),
                col("IS_NULLABLE", DataType.VARCHAR),
                col("SPECIFIC_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getColumnPrivileges(String catalog, String schema, String table, String columnNamePattern) {
        return emptyResult(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("GRANTOR", DataType.VARCHAR),
                col("GRANTEE", DataType.VARCHAR),
                col("PRIVILEGE", DataType.VARCHAR),
                col("IS_GRANTABLE", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getTablePrivileges(String catalog, String schemaPattern, String tableNamePattern) {
        return emptyResult(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("GRANTOR", DataType.VARCHAR),
                col("GRANTEE", DataType.VARCHAR),
                col("PRIVILEGE", DataType.VARCHAR),
                col("IS_GRANTABLE", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope, boolean nullable)
            throws SQLException {
        return catalogQuery(CatalogQueries.Kind.BEST_ROW_IDENTIFIER, Collections.singletonList(table));
    }

    @Override
    public ResultSet getVersionColumns(String catalog, String schema, String table) {
        return emptyResult(
                col("SCOPE", DataType.INT),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("TYPE_NAME", DataType.VARCHAR),
                col("COLUMN_SIZE", DataType.INT),
                col("BUFFER_LENGTH", DataType.INT),
                col("DECIMAL_DIGITS", DataType.INT),
                col("PSEUDO_COLUMN", DataType.INT)
        );
    }

    @Override
    public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
        return catalogQuery(CatalogQueries.Kind.EXPORTED_KEYS, Collections.singletonList(table));
    }

    @Override
    public ResultSet getCrossReference(String parentCatalog, String parentSchema, String parentTable, String foreignCatalog, String foreignSchema, String foreignTable)
            throws SQLException {
        return catalogQuery(CatalogQueries.Kind.CROSS_REFERENCE, Arrays.asList(parentTable, foreignTable));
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
        return emptyResult(
                col("TYPE_CAT", DataType.VARCHAR),
                col("TYPE_SCHEM", DataType.VARCHAR),
                col("TYPE_NAME", DataType.VARCHAR),
                col("CLASS_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("REMARKS", DataType.VARCHAR),
                col("BASE_TYPE", DataType.INT)
        );
    }

    @Override
    public boolean supportsSavepoints() {
        return true;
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
        return emptyResult(
                col("TYPE_CAT", DataType.VARCHAR),
                col("TYPE_SCHEM", DataType.VARCHAR),
                col("TYPE_NAME", DataType.VARCHAR),
                col("SUPERTYPE_CAT", DataType.VARCHAR),
                col("SUPERTYPE_SCHEM", DataType.VARCHAR),
                col("SUPERTYPE_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getSuperTables(String catalog, String schemaPattern, String tableNamePattern) {
        return emptyResult(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("SUPERTABLE_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getAttributes(String catalog, String schemaPattern, String typeNamePattern, String attributeNamePattern) {
        return emptyResult(
                col("TYPE_CAT", DataType.VARCHAR),
                col("TYPE_SCHEM", DataType.VARCHAR),
                col("TYPE_NAME", DataType.VARCHAR),
                col("ATTR_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("ATTR_TYPE_NAME", DataType.VARCHAR),
                col("ATTR_SIZE", DataType.INT),
                col("DECIMAL_DIGITS", DataType.INT),
                col("NUM_PREC_RADIX", DataType.INT),
                col("NULLABLE", DataType.INT),
                col("REMARKS", DataType.VARCHAR),
                col("ATTR_DEF", DataType.VARCHAR),
                col("SQL_DATA_TYPE", DataType.INT),
                col("SQL_DATETIME_SUB", DataType.INT),
                col("CHAR_OCTET_LENGTH", DataType.INT),
                col("ORDINAL_POSITION", DataType.INT),
                col("IS_NULLABLE", DataType.VARCHAR),
                col("SCOPE_CATALOG", DataType.VARCHAR),
                col("SCOPE_SCHEMA", DataType.VARCHAR),
                col("SCOPE_TABLE", DataType.VARCHAR),
                col("SOURCE_DATA_TYPE", DataType.INT)
        );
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
        return true;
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
        return emptyResult(
                col("NAME", DataType.VARCHAR),
                col("MAX_LEN", DataType.INT),
                col("DEFAULT_VALUE", DataType.VARCHAR),
                col("DESCRIPTION", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getFunctions(String catalog, String schemaPattern, String functionNamePattern) {
        return emptyResult(
                col("FUNCTION_CAT", DataType.VARCHAR),
                col("FUNCTION_SCHEM", DataType.VARCHAR),
                col("FUNCTION_NAME", DataType.VARCHAR),
                col("REMARKS", DataType.VARCHAR),
                col("FUNCTION_TYPE", DataType.INT),
                col("SPECIFIC_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getFunctionColumns(String catalog, String schemaPattern, String functionNamePattern, String columnNamePattern) {
        return emptyResult(
                col("FUNCTION_CAT", DataType.VARCHAR),
                col("FUNCTION_SCHEM", DataType.VARCHAR),
                col("FUNCTION_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("COLUMN_TYPE", DataType.INT),
                col("DATA_TYPE", DataType.INT),
                col("TYPE_NAME", DataType.VARCHAR),
                col("PRECISION", DataType.INT),
                col("LENGTH", DataType.INT),
                col("SCALE", DataType.INT),
                col("RADIX", DataType.INT),
                col("NULLABLE", DataType.INT),
                col("REMARKS", DataType.VARCHAR),
                col("CHAR_OCTET_LENGTH", DataType.INT),
                col("ORDINAL_POSITION", DataType.INT),
                col("IS_NULLABLE", DataType.VARCHAR),
                col("SPECIFIC_NAME", DataType.VARCHAR)
        );
    }

    @Override
    public ResultSet getPseudoColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern) {
        return emptyResult(
                col("TABLE_CAT", DataType.VARCHAR),
                col("TABLE_SCHEM", DataType.VARCHAR),
                col("TABLE_NAME", DataType.VARCHAR),
                col("COLUMN_NAME", DataType.VARCHAR),
                col("DATA_TYPE", DataType.INT),
                col("COLUMN_SIZE", DataType.INT),
                col("DECIMAL_DIGITS", DataType.INT),
                col("NUM_PREC_RADIX", DataType.INT),
                col("COLUMN_USAGE", DataType.VARCHAR),
                col("REMARKS", DataType.VARCHAR),
                col("CHAR_OCTET_LENGTH", DataType.INT),
                col("IS_NULLABLE", DataType.VARCHAR)
        );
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
}

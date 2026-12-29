package com.seon.seonsql.sql;

import com.seon.seonsql.catalog.CheckConstraint;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

public final class SqlParser {
    private final String sql;
    private final List<Token> tokens;
    private final boolean hasRowId;
    private static final int MAX_DEPTH = 200;

    private int pos;
    private int paramCounter;
    private int depth;
    private int nextValueCalls;
    /** Window functions of the SELECT that is being read, or outside of any. */
    private int windowCalls;
    /** Tokens that row values stand for beyond those of the text, as their comparisons use a value more than once. */
    private long repeated;

    public SqlParser(String sql) {
        this.sql = sql;
        SqlLexer lexer = new SqlLexer(sql);
        this.tokens = lexer.tokenize();
        this.hasRowId = lexer.hasRowId();
        this.pos = 0;
        this.paramCounter = 0;
    }

    public static Statement parse(String sql) {
        SqlParser parser = new SqlParser(sql);
        Statement stmt = parser.parseStatement();
        while (parser.match(TokenType.SEMICOLON)) {
        }
        if (parser.peek().type() != TokenType.EOF) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected token: " + parser.peek().text());
        }
        parser.expectNoWindowSince(0);
        return stmt;
    }

    public static int countParameters(String sql) {
        List<Token> toks = new SqlLexer(sql).tokenize();
        int count = 0;
        for (Token t : toks) {
            if (t.type() == TokenType.PARAM) {
                if ("?".equals(t.text())) {
                    count++;
                } else {
                    int idx = paramIndex(t.text());
                    if (idx > count) {
                        count = idx;
                    }
                }
            }
        }
        return count;
    }

    /** @throws SeonSqlException 42000 for $0, a non-number or an index above 65535 (the PostgreSQL limit) */
    private static int paramIndex(String text) {
        int idx;
        try {
            idx = Integer.parseInt(text.substring(1));
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Invalid parameter: " + text, e);
        }
        if (idx < 1 || idx > 65535) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Parameter index out of range: " + text);
        }
        return idx;
    }

    private static int intArgument(Token t) {
        try {
            return Integer.parseInt(t.text());
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected an integer type argument: " + t.text(), e);
        }
    }

    private static BigDecimal decimalLiteral(String txt) {
        try {
            return new BigDecimal(txt);
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Numeric literal out of range: " + txt, e);
        }
    }

    private Statement parseStatement() {
        if (peek().isKeyword("SELECT") || check(TokenType.LPAREN)) {
            return parseQuery();
        }
        if (peek().isKeyword("INSERT")) {
            return parseInsert();
        }
        if (peek().isKeyword("UPDATE")) {
            return parseUpdate();
        }
        if (peek().isKeyword("DELETE")) {
            return parseDelete();
        }
        if (peek().isKeyword("MERGE")) {
            return parseMerge();
        }
        if (peek().isKeyword("CREATE")) {
            return parseCreate();
        }
        if (peek().isKeyword("DROP")) {
            return parseDrop();
        }
        if (peek().isKeyword("ALTER")) {
            return parseAlter();
        }
        if (peek().isKeyword("BEGIN") || peek().isKeyword("START")) {
            return parseBegin();
        }
        if (peek().isKeyword("COMMIT")) {
            advance();
            matchKeyword("TRANSACTION");
            matchKeyword("WORK");
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.COMMIT);
        }
        if (peek().isKeyword("ROLLBACK")) {
            advance();
            matchKeyword("TRANSACTION");
            matchKeyword("WORK");
            if (matchKeyword("TO")) {
                matchKeyword("SAVEPOINT");
                return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.ROLLBACK_TO, expectIdentifier());
            }
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.ROLLBACK);
        }
        if (matchKeyword("SAVEPOINT")) {
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.SAVEPOINT, expectIdentifier());
        }
        if (matchKeyword("RELEASE")) {
            matchKeyword("SAVEPOINT");
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.RELEASE, expectIdentifier());
        }
        if (peek().isKeyword("CALL")) {
            advance();
            Expr expr = parseExpression();
            return new Statement.SelectStmt(
                    false,
                    List.of(new Statement.SelectItem(expr, null, false, null)),
                    null,
                    List.of(),
                    null,
                    List.of(),
                    null,
                    List.of(),
                    null,
                    null,
                    false,
                    Statement.LockWait.DEFAULT
            );
        }
        if (peek().isKeyword("SET") || peek().isKeyword("SHOW")) {
            while (peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
                advance();
            }
            return new Statement.NoOpStmt("session");
        }
        if (matchKeyword("COMMENT")) {
            return parseComment();
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unsupported or invalid SQL statement near: " + peek().text());
    }

    /** Comments are not kept, so nobody checks that the table or column exists. */
    private Statement parseComment() {
        expectKeyword("ON");
        if (!matchKeyword("TABLE")) {
            expectKeyword("COLUMN");
        }
        do {
            expectIdentifier();
        } while (match(TokenType.DOT));
        expectKeyword("IS");
        if (!matchKeyword("NULL")) {
            expect(TokenType.STRING);
        }
        return new Statement.NoOpStmt("comment");
    }

    private Statement parseBegin() {
        if (matchKeyword("BEGIN")) {
            matchKeyword("TRANSACTION");
            matchKeyword("WORK");
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.BEGIN);
        }
        expectKeyword("START");
        expectKeyword("TRANSACTION");
        return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.BEGIN);
    }

    private Statement parseCreate() {
        expectKeyword("CREATE");
        if (matchKeyword("TABLE")) {
            return parseCreateTable(false);
        }
        if (matchKeyword("GLOBAL")) {
            expectKeyword("TEMPORARY");
            expectKeyword("TABLE");
            return parseCreateTable(true);
        }
        if (matchKeyword("UNIQUE")) {
            expectKeyword("INDEX");
            return parseCreateIndex(true);
        }
        if (matchKeyword("INDEX")) {
            return parseCreateIndex(false);
        }
        if (matchKeyword("SEQUENCE")) {
            return parseCreateSequence();
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected CREATE target: " + peek().text());
    }

    private Statement.CreateTableStmt parseCreateTable(boolean isTemporary) {
        boolean ifNotExists = false;
        if (matchKeyword("IF")) {
            expectKeyword("NOT");
            expectKeyword("EXISTS");
            ifNotExists = true;
        }
        String tableName = parseObjectName();
        expect(TokenType.LPAREN);

        List<ColumnDefinition> columns = new ArrayList<>();
        List<String> primaryKeyColumns = new ArrayList<>();
        List<ForeignKeyDefinition> foreignKeys = new ArrayList<>();
        List<Statement.CreateTableStmt.UniqueKey> uniqueConstraints = new ArrayList<>();
        List<CheckConstraint> checks = new ArrayList<>();

        while (!check(TokenType.RPAREN) && !check(TokenType.EOF)) {
            if (isTableConstraintStart()) {
                parseTableConstraint(primaryKeyColumns, foreignKeys, uniqueConstraints, checks);
            } else {
                ColumnDefinition col = parseColumnDefinition(primaryKeyColumns, foreignKeys, checks);
                columns.add(col);
            }
            if (!match(TokenType.COMMA)) {
                break;
            }
        }
        expect(TokenType.RPAREN);

        if (!primaryKeyColumns.isEmpty()) {
            List<ColumnDefinition> updated = new ArrayList<>(columns.size());
            for (ColumnDefinition col : columns) {
                boolean isPk = primaryKeyColumns.stream().anyMatch(pk -> pk.equalsIgnoreCase(col.getName()));
                // withPrimaryKey folds UNIQUE into the PK flag, so a composite PK keeps it as an explicit key
                if (isPk && primaryKeyColumns.size() > 1 && col.isUnique() && !col.isPrimaryKey()) {
                    uniqueConstraints.add(new Statement.CreateTableStmt.UniqueKey(
                            "__uq_" + col.getName().toLowerCase(), List.of(col.getName())));
                }
                updated.add(isPk ? col.withPrimaryKey(true) : col);
            }
            columns = updated;
        }

        if (isTemporary) {
            if (matchKeyword("ON")) {
                expectKeyword("COMMIT");
                expectKeyword("DELETE");
                expectKeyword("ROWS");
            }
            matchKeyword("TRANSACTIONAL");
        }
        return new Statement.CreateTableStmt(tableName, ifNotExists, columns, primaryKeyColumns, foreignKeys, uniqueConstraints, checks,
                isTemporary);
    }

    private boolean isTableConstraintStart() {
        return peek().isKeyword("CONSTRAINT")
                || peek().isKeyword("PRIMARY")
                || peek().isKeyword("UNIQUE")
                || peek().isKeyword("FOREIGN")
                || peek().isKeyword("CHECK");
    }

    private void parseTableConstraint(
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<Statement.CreateTableStmt.UniqueKey> uniqueConstraints,
            List<CheckConstraint> checks
    ) {
        String constraintName = null;
        if (matchKeyword("CONSTRAINT")) {
            constraintName = expectIdentifier();
        }
        if (matchKeyword("PRIMARY")) {
            expectKeyword("KEY");
            List<String> cols = parseIdentifierListInParens();
            for (String c : cols) {
                if (primaryKeyColumns.stream().noneMatch(p -> p.equalsIgnoreCase(c))) {
                    primaryKeyColumns.add(c);
                }
            }
        } else if (matchKeyword("UNIQUE")) {
            uniqueConstraints.add(new Statement.CreateTableStmt.UniqueKey(constraintName, parseIdentifierListInParens()));
        } else if (matchKeyword("FOREIGN")) {
            expectKeyword("KEY");
            List<String> cols = parseIdentifierListInParens();
            expectKeyword("REFERENCES");
            String refTable = parseObjectName();
            List<String> refCols = check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
            ForeignKeyDefinition.Action[] actions = parseReferentialActions();
            if (!cols.isEmpty()) {
                foreignKeys.add(new ForeignKeyDefinition(constraintName, cols, refTable, refCols, actions[0], actions[1]));
            }
        } else if (matchKeyword("CHECK")) {
            checks.add(parseCheckClause(constraintName));
        } else {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unknown table constraint near: " + peek().text());
        }
    }

    private ColumnDefinition parseColumnDefinition(
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<CheckConstraint> checks
    ) {
        String colName = expectIdentifier();
        String constraintName = null;
        ParsedType parsedType = parseDataType();
        boolean nullable = true;
        boolean primaryKey = false;
        boolean autoIncrement = parsedType.serial;
        boolean unique = false;
        String defaultLiteral = null;

        while (!check(TokenType.COMMA) && !check(TokenType.RPAREN) && !check(TokenType.EOF)) {
            if (matchKeyword("NOT")) {
                expectKeyword("NULL");
                nullable = false;
            } else if (matchKeyword("NULL")) {
                nullable = true;
            } else if (matchKeyword("PRIMARY")) {
                expectKeyword("KEY");
                primaryKey = true;
                nullable = false;
                if (primaryKeyColumns.stream().noneMatch(p -> p.equalsIgnoreCase(colName))) {
                    primaryKeyColumns.add(colName);
                }
            } else if (matchKeyword("UNIQUE")) {
                unique = true;
            } else if (matchKeyword("AUTO_INCREMENT") || matchKeyword("AUTOINCREMENT") || matchKeyword("IDENTITY")) {
                autoIncrement = true;
            } else if (matchKeyword("GENERATED")) {
                if (matchKeyword("ALWAYS")) {
                    expectKeyword("AS");
                    expectKeyword("IDENTITY");
                } else {
                    expectKeyword("BY");
                    expectKeyword("DEFAULT");
                    expectKeyword("AS");
                    expectKeyword("IDENTITY");
                }
                if (check(TokenType.LPAREN)) {
                    skipBalancedParens();
                }
                autoIncrement = true;
            } else if (matchKeyword("DEFAULT")) {
                defaultLiteral = parseDefaultLiteral();
            } else if (matchKeyword("CHECK")) {
                checks.add(parseCheckClause(constraintName));
                constraintName = null;
            } else if (matchKeyword("REFERENCES")) {
                String refTable = parseObjectName();
                List<String> refCols = check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
                ForeignKeyDefinition.Action[] actions = parseReferentialActions();
                foreignKeys.add(new ForeignKeyDefinition(constraintName, List.of(colName), refTable, refCols, actions[0], actions[1]));
                constraintName = null;
            } else if (matchKeyword("CONSTRAINT")) {
                constraintName = expectIdentifier();
            } else {
                break;
            }
        }

        return new ColumnDefinition(
                colName,
                parsedType.type,
                nullable,
                primaryKey,
                autoIncrement,
                unique,
                defaultLiteral,
                parsedType.length,
                parsedType.precision,
                parsedType.scale
        );
    }

    private String parseDefaultLiteral() {
        if (matchKeyword("NULL")) {
            return null;
        }
        if (matchKeyword("TRUE")) {
            return "true";
        }
        if (matchKeyword("FALSE")) {
            return "false";
        }
        if (matchKeyword("CURRENT_TIMESTAMP")) {
            if (check(TokenType.LPAREN)) {
                skipBalancedParens();
            }
            return "CURRENT_TIMESTAMP";
        }
        if (matchKeyword("CURRENT_DATE")) {
            return "CURRENT_DATE";
        }
        if (matchKeyword("CURRENT_TIME") || matchKeyword("LOCALTIME")) {
            if (check(TokenType.LPAREN)) {
                skipBalancedParens();
            }
            return "CURRENT_TIME";
        }
        if (match(TokenType.MINUS)) {
            Token num = expect(TokenType.NUMBER);
            return "-" + num.text();
        }
        if (check(TokenType.NUMBER) || check(TokenType.STRING) || check(TokenType.IDENTIFIER)) {
            return advance().text();
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Invalid DEFAULT value near: " + peek().text());
    }

    /** @return {onDelete, onUpdate}; an omitted clause is NO ACTION */
    private ForeignKeyDefinition.Action[] parseReferentialActions() {
        ForeignKeyDefinition.Action[] actions = {null, null};
        // NOT belongs to a following NOT NULL unless DEFERRABLE comes next
        while (peek().isKeyword("ON") || peek().isKeyword("DEFERRABLE")
                || peek().isKeyword("NOT") && peekAt(1).isKeyword("DEFERRABLE")) {
            if (matchKeyword("ON")) {
                int slot;
                if (matchKeyword("DELETE")) {
                    slot = 0;
                } else {
                    expectKeyword("UPDATE");
                    slot = 1;
                }
                if (actions[slot] != null) {
                    throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Duplicate ON " + (slot == 0 ? "DELETE" : "UPDATE") + " clause");
                }
                if (matchKeyword("NO")) {
                    expectKeyword("ACTION");
                    actions[slot] = ForeignKeyDefinition.Action.NO_ACTION;
                } else if (matchKeyword("CASCADE")) {
                    actions[slot] = ForeignKeyDefinition.Action.CASCADE;
                } else if (matchKeyword("SET")) {
                    if (matchKeyword("NULL")) {
                        actions[slot] = ForeignKeyDefinition.Action.SET_NULL;
                    } else {
                        expectKeyword("DEFAULT");
                        actions[slot] = ForeignKeyDefinition.Action.SET_DEFAULT;
                    }
                } else {
                    expectKeyword("RESTRICT");
                    actions[slot] = ForeignKeyDefinition.Action.RESTRICT;
                }
            } else if (matchKeyword("NOT")) {
                expectKeyword("DEFERRABLE");
            } else if (matchKeyword("DEFERRABLE")) {
                if (matchKeyword("INITIALLY")) {
                    advance();
                }
            } else {
                break;
            }
        }
        for (int i = 0; i < actions.length; i++) {
            if (actions[i] == null) {
                actions[i] = ForeignKeyDefinition.Action.NO_ACTION;
            }
        }
        return actions;
    }

    private ParsedType parseDataType() {
        String first = expectIdentifier().toUpperCase();
        boolean serial = "SERIAL".equals(first) || "BIGSERIAL".equals(first);
        String full = first;
        if ("DOUBLE".equals(first) && matchKeyword("PRECISION")) {
            full = "DOUBLE PRECISION";
        } else if (("CHARACTER".equals(first) || "BINARY".equals(first)) && matchKeyword("VARYING")) {
            full = first + " VARYING";
        } else if ("BINARY".equals(first) && matchKeyword("LARGE")) {
            expectKeyword("OBJECT");
            full = "BINARY LARGE OBJECT";
        }

        // 0 = unbounded; only character and binary types with an explicit (n) are length-checked on assignment
        int length = 0;
        int precision = 0;
        int scale = 0;

        if ("ENUM".equals(full)) {
            if (check(TokenType.LPAREN)) {
                skipBalancedParens();
            }
            return new ParsedType(DataType.VARCHAR, false, 0, 0, 0);
        }

        if (match(TokenType.LPAREN)) {
            Token firstNum = expect(TokenType.NUMBER);
            int n1 = intArgument(firstNum);
            if (match(TokenType.COMMA)) {
                Token secondNum = expect(TokenType.NUMBER);
                precision = n1;
                scale = intArgument(secondNum);
            } else {
                precision = n1;
                if (hasLength(full)) {
                    length = n1;
                } else if ("TIME".equals(full)) {
                    precision = 0;
                    scale = Math.min(n1, 6);
                }
            }
            expect(TokenType.RPAREN);
        }

        if ("TIMESTAMP".equals(full) || "TIME".equals(full)) {
            boolean isZoned = matchKeyword("WITH");
            if (isZoned || matchKeyword("WITHOUT")) {
                expectKeyword("TIME");
                expectKeyword("ZONE");
                full += isZoned ? " WITH TIME ZONE" : " WITHOUT TIME ZONE";
            }
        }

        DataType dataType = DataType.fromSqlName(full);
        if (dataType == DataType.BINARY) {
            scale = "BINARY".equals(full) ? ColumnDefinition.BINARY_SCALE
                    : "BLOB".equals(full) || "BINARY LARGE OBJECT".equals(full) ? ColumnDefinition.BLOB_SCALE : 0;
        } else if (dataType == DataType.VARCHAR) {
            scale = switch (full) {
                case "UUID" -> ColumnDefinition.UUID_SCALE;
                case "CHAR", "CHARACTER", "NCHAR" -> ColumnDefinition.CHAR_SCALE;
                case "CLOB" -> ColumnDefinition.CLOB_SCALE;
                default -> 0;
            };
        }
        return new ParsedType(dataType, serial, length, precision, scale);
    }

    private static boolean hasLength(String typeName) {
        return switch (typeName) {
            case "VARCHAR", "CHARACTER VARYING", "NVARCHAR", "CHAR", "CHARACTER", "NCHAR", "BINARY", "VARBINARY", "BINARY VARYING" -> true;
            default -> false;
        };
    }

    private Statement.CreateIndexStmt parseCreateIndex(boolean unique) {
        boolean ifNotExists = false;
        if (matchKeyword("IF")) {
            expectKeyword("NOT");
            expectKeyword("EXISTS");
            ifNotExists = true;
        }
        String indexName = expectIdentifier();
        expectKeyword("ON");
        String tableName = parseObjectName();
        expect(TokenType.LPAREN);
        List<String> cols = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            do {
                cols.add(expectIdentifier());
                matchKeyword("ASC");
                matchKeyword("DESC");
                if (matchKeyword("NULLS")) {
                    if (!matchKeyword("FIRST")) {
                        matchKeyword("LAST");
                    }
                }
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN);
        return new Statement.CreateIndexStmt(indexName, tableName, cols, unique, ifNotExists);
    }

    private Statement.CreateSequenceStmt parseCreateSequence() {
        boolean ifNotExists = false;
        if (matchKeyword("IF")) {
            expectKeyword("NOT");
            expectKeyword("EXISTS");
            ifNotExists = true;
        }
        String name = parseObjectName();
        long startWith = 1L;
        long incrementBy = 1L;
        while (peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
            if (matchKeyword("START")) {
                matchKeyword("WITH");
                startWith = parseSignedLong();
            } else if (matchKeyword("INCREMENT")) {
                matchKeyword("BY");
                incrementBy = parseSignedLong();
            } else {
                advance();
            }
        }
        return new Statement.CreateSequenceStmt(name, startWith, incrementBy, ifNotExists);
    }

    private long parseSignedLong() {
        boolean neg = match(TokenType.MINUS);
        String txt = expect(TokenType.NUMBER).text();
        long v;
        try {
            v = Long.parseLong(txt);
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Sequence value out of range: " + txt, e);
        }
        return neg ? -v : v;
    }

    private Statement parseDrop() {
        expectKeyword("DROP");
        if (matchKeyword("TABLE")) {
            boolean ifExists = false;
            if (matchKeyword("IF")) {
                expectKeyword("EXISTS");
                ifExists = true;
            }
            String tableName = parseObjectName();
            boolean cascade = matchKeyword("CASCADE");
            matchKeyword("RESTRICT");
            return new Statement.DropTableStmt(tableName, ifExists, cascade);
        }
        if (matchKeyword("INDEX")) {
            boolean ifExists = false;
            if (matchKeyword("IF")) {
                expectKeyword("EXISTS");
                ifExists = true;
            }
            String indexName = parseObjectName();
            return new Statement.DropIndexStmt(indexName, ifExists);
        }
        if (matchKeyword("SEQUENCE")) {
            boolean ifExists = false;
            if (matchKeyword("IF")) {
                expectKeyword("EXISTS");
                ifExists = true;
            }
            String seqName = parseObjectName();
            matchKeyword("CASCADE");
            matchKeyword("RESTRICT");
            return new Statement.DropSequenceStmt(seqName, ifExists);
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unsupported DROP target: " + peek().text());
    }

    private Statement.AlterTableStmt parseAlter() {
        expectKeyword("ALTER");
        expectKeyword("TABLE");
        boolean ifExists = false;
        if (matchKeyword("IF")) {
            expectKeyword("EXISTS");
            ifExists = true;
        }
        String tableName = parseObjectName();
        if (matchKeyword("ADD")) {
            if (isTableConstraintStart()) {
                String constraintName = null;
                if (matchKeyword("CONSTRAINT")) {
                    constraintName = expectIdentifier();
                }
                if (matchKeyword("FOREIGN")) {
                    expectKeyword("KEY");
                    List<String> cols = parseIdentifierListInParens();
                    expectKeyword("REFERENCES");
                    String refTable = parseObjectName();
                    List<String> refCols = check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
                    ForeignKeyDefinition.Action[] actions = parseReferentialActions();
                    ForeignKeyDefinition fk = new ForeignKeyDefinition(constraintName, cols, refTable, refCols, actions[0], actions[1]);
                    return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_FOREIGN_KEY, null, fk, List.of(),
                            constraintName, null, null, false);
                }
                if (matchKeyword("UNIQUE")) {
                    return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_UNIQUE, null, null,
                            parseIdentifierListInParens(), constraintName, null, null, false);
                }
                if (matchKeyword("PRIMARY")) {
                    expectKeyword("KEY");
                    return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_PRIMARY_KEY, null, null,
                            parseIdentifierListInParens(), constraintName, null, null, false);
                }
                if (matchKeyword("CHECK")) {
                    CheckConstraint chk = parseCheckClause(constraintName);
                    return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_CHECK, null, null, List.of(),
                            constraintName, null, chk, false);
                }
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unsupported ALTER TABLE ADD CONSTRAINT near: " + peek().text());
            }
            matchKeyword("COLUMN");
            boolean ifNotExists = false;
            if (matchKeyword("IF")) {
                expectKeyword("NOT");
                expectKeyword("EXISTS");
                ifNotExists = true;
            }
            List<ForeignKeyDefinition> fks = new ArrayList<>();
            List<CheckConstraint> checks = new ArrayList<>();
            ColumnDefinition col = parseColumnDefinition(new ArrayList<>(), fks, checks);
            if (checks.size() > 1) {
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Only one CHECK per added column is supported");
            }
            return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_COLUMN, col, fks.isEmpty() ? null : fks.get(0),
                    List.of(), null, null, checks.isEmpty() ? null : checks.get(0), ifNotExists);
        }
        if (matchKeyword("DROP")) {
            boolean constraint = matchKeyword("CONSTRAINT");
            if (!constraint) {
                matchKeyword("COLUMN");
            }
            boolean ifTargetExists = false;
            if (matchKeyword("IF")) {
                expectKeyword("EXISTS");
                ifTargetExists = true;
            }
            String name = expectIdentifier();
            matchKeyword("CASCADE");
            matchKeyword("RESTRICT");
            Statement.AlterTableStmt.AlterAction action = constraint
                    ? Statement.AlterTableStmt.AlterAction.DROP_CONSTRAINT
                    : Statement.AlterTableStmt.AlterAction.DROP_COLUMN;
            return alter(tableName, ifExists, action, null, null, List.of(), null, name, null, ifTargetExists);
        }
        if (matchKeyword("ALTER")) {
            matchKeyword("COLUMN");
            String name = expectIdentifier();
            if (matchKeyword("SET") && matchKeyword("DATA")) {
                expectKeyword("TYPE");
                ParsedType type = parseDataType();
                if (type.serial()) {
                    throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "ALTER COLUMN cannot turn " + name + " into a serial column");
                }
                ColumnDefinition col = new ColumnDefinition(name, type.type(), true, false, false, false, null,
                        type.length(), type.precision(), type.scale());
                return alter(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ALTER_COLUMN_TYPE, col, null, List.of(),
                        null, null, null, false);
            }
        }
        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unsupported ALTER TABLE form near: " + peek().text());
    }

    private static Statement.AlterTableStmt alter(
            String tableName,
            boolean ifExists,
            Statement.AlterTableStmt.AlterAction action,
            ColumnDefinition addedColumn,
            ForeignKeyDefinition addedForeignKey,
            List<String> constraintColumns,
            String constraintName,
            String droppedName,
            CheckConstraint addedCheck,
            boolean ifColumnExists
    ) {
        return new Statement.AlterTableStmt(tableName, ifExists, action, addedColumn, addedForeignKey, constraintColumns,
                constraintName, droppedName, addedCheck, ifColumnExists);
    }

    /** Parses "(expr)" after CHECK and keeps the original text between the parentheses. */
    private CheckConstraint parseCheckClause(String constraintName) {
        Token open = expect(TokenType.LPAREN);
        int savedParams = paramCounter;
        parseExpression();
        Token close = expect(TokenType.RPAREN);
        paramCounter = savedParams;
        return new CheckConstraint(constraintName, sql.substring(open.position() + 1, close.position()).trim());
    }

    /** Parses a stored expression such as CHECK text; the whole input must be one expression. */
    public static Expr parseStandaloneExpression(String text) {
        SqlParser parser = new SqlParser(text);
        Expr expr = parser.parseExpression();
        if (parser.peek().type() != TokenType.EOF) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected token: " + parser.peek().text());
        }
        return expr;
    }

    private Statement.InsertStmt parseInsert() {
        expectKeyword("INSERT");
        expectKeyword("INTO");
        String tableName = parseObjectName();
        List<String> columns = new ArrayList<>();
        if (check(TokenType.LPAREN) && peekAt(1).type() != TokenType.LPAREN && !peekAt(1).isKeyword("SELECT")) {
            columns = parseIdentifierListInParens();
        }
        if (peek().isKeyword("SELECT") || check(TokenType.LPAREN)) {
            return new Statement.InsertStmt(tableName, columns, List.of(), parseQuery());
        }
        List<List<Expr>> rows = new ArrayList<>();
        if (matchKeyword("DEFAULT")) {
            expectKeyword("VALUES");
            rows.add(List.of());
        } else {
            expectKeyword("VALUES");
            do {
                expect(TokenType.LPAREN);
                List<Expr> row = new ArrayList<>();
                if (!check(TokenType.RPAREN)) {
                    do {
                        row.add(parseExpression());
                    } while (match(TokenType.COMMA));
                }
                expect(TokenType.RPAREN);
                rows.add(row);
            } while (match(TokenType.COMMA));
        }
        if (matchKeyword("RETURNING")) {
            while (peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
                advance();
            }
        }
        return new Statement.InsertStmt(tableName, columns, rows);
    }

    /** Reads a query wherever one may stand; UNION and its like become SELECT * of what they combine. */
    private Statement.SelectStmt parseQuery() {
        Statement.QuerySource query = parseCombinedQuery();
        return query instanceof Statement.SelectStmt select ? select
                : Statement.SelectStmt.ofAll(query, List.of(), null, null, false, Statement.LockWait.DEFAULT);
    }

    /** @throws SeonSqlException 54001 when UNION, UNION ALL and EXCEPT alternate more than MAX_DEPTH times */
    private Statement.QuerySource parseCombinedQuery() {
        boolean isPlainSelect = peek().isKeyword("SELECT");
        Statement.QuerySource query = parseIntersection();
        int depthBefore = depth;
        while (true) {
            Statement.SetOperator operator;
            if (matchKeyword("UNION")) {
                operator = matchKeyword("ALL") ? Statement.SetOperator.UNION_ALL : matchDistinct(Statement.SetOperator.UNION);
            } else if (matchKeyword("EXCEPT")) {
                operator = matchDistinct(Statement.SetOperator.EXCEPT);
            } else {
                break;
            }
            if (query instanceof Statement.SetOperation chain && chain.operator() != operator) {
                descend();
            }
            query = combine(operator, query, parseIntersection());
        }
        depth = depthBefore;
        return parseQueryEnd(query, isPlainSelect && query instanceof Statement.SelectStmt);
    }

    private Statement.QuerySource parseIntersection() {
        Statement.QuerySource query = parseOperand();
        while (matchKeyword("INTERSECT")) {
            matchDistinct(Statement.SetOperator.INTERSECT);
            query = combine(Statement.SetOperator.INTERSECT, query, parseOperand());
        }
        return query;
    }

    private Statement.QuerySource parseOperand() {
        if (!match(TokenType.LPAREN)) {
            return parseSelect();
        }
        descend();
        try {
            Statement.QuerySource query = parseCombinedQuery();
            expect(TokenType.RPAREN);
            return query;
        } finally {
            depth--;
        }
    }

    /** A chain of one operator becomes one operation, so that a long UNION ALL does not nest. */
    private static Statement.SetOperation combine(Statement.SetOperator operator, Statement.QuerySource left, Statement.QuerySource right) {
        int leftCount = columnCount(left);
        int rightCount = columnCount(right);
        if (leftCount >= 0 && rightCount >= 0 && leftCount != rightCount) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, operator.name().replace('_', ' ') + " of " + leftCount + " and "
                    + rightCount + " columns");
        }
        if (left instanceof Statement.SetOperation chain && chain.operator() == operator) {
            chain.inputs().add(right);
            return chain;
        }
        return new Statement.SetOperation(operator, new ArrayList<>(List.of(left, right)));
    }

    /** @return operator, whose name was just read; DISTINCT is what it does without ALL */
    private Statement.SetOperator matchDistinct(Statement.SetOperator operator) {
        if (!matchKeyword("DISTINCT") && peek().isKeyword("ALL")) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, operator + " ALL is not supported");
        }
        return operator;
    }

    /** Reads a SELECT up to HAVING. */
    private Statement.SelectStmt parseSelect() {
        expectKeyword("SELECT");
        int outerWindowCalls = windowCalls;
        windowCalls = 0;
        boolean distinct = matchKeyword("DISTINCT");

        List<Statement.SelectItem> items = new ArrayList<>();
        do {
            if (match(TokenType.STAR)) {
                items.add(new Statement.SelectItem(null, null, true, null));
            } else if (check(TokenType.IDENTIFIER) && peekAt(1).type() == TokenType.DOT && peekAt(2).type() == TokenType.STAR) {
                String qualifier = advance().text();
                advance();
                advance();
                items.add(new Statement.SelectItem(null, null, true, qualifier));
            } else {
                Expr expr = parseExpression();
                String alias = parseOptionalAlias();
                items.add(new Statement.SelectItem(expr, alias, false, null));
            }
        } while (match(TokenType.COMMA));
        int selected = windowCalls;

        Statement.TableRef from = null;
        List<Statement.JoinClause> joins = new ArrayList<>();
        if (matchKeyword("FROM")) {
            from = parseTableRef();
            while (true) {
                if (match(TokenType.COMMA)) {
                    Statement.TableRef right = parseTableRef();
                    joins.add(new Statement.JoinClause(Statement.JoinType.CROSS, right, null));
                } else if (isJoinStart()) {
                    joins.add(parseJoinClause());
                } else if (isUnsupportedJoin()) {
                    boolean isNatural = peek().isKeyword("NATURAL");
                    throw new SeonSqlException(isNatural ? SqlState.SYNTAX_ERROR : SqlState.UNSUPPORTED_FEATURE,
                            isNatural ? "NATURAL JOIN is not supported, write the columns behind ON" : "FULL JOIN is not supported");
                } else {
                    break;
                }
            }
        }

        Expr where = null;
        if (matchKeyword("WHERE")) {
            where = parseExpression();
        }

        List<Expr> groupBy = new ArrayList<>();
        if (matchKeyword("GROUP")) {
            expectKeyword("BY");
            do {
                groupBy.add(parseExpression());
            } while (match(TokenType.COMMA));
        }

        Expr having = null;
        if (matchKeyword("HAVING")) {
            having = parseExpression();
        }

        expectNoWindowSince(selected);
        windowCalls = outerWindowCalls;
        return new Statement.SelectStmt(distinct, items, from, joins, where, groupBy, having, List.of(), null, null, false,
                Statement.LockWait.DEFAULT, selected > 0);
    }

    /** @throws SeonSqlException 0A000 when windowCalls has grown, which only the select list and ORDER BY may do */
    private void expectNoWindowSince(int before) {
        if (windowCalls != before) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "Window functions are only supported in the select list and ORDER BY of a SELECT");
        }
    }

    /**
     * Reads ORDER BY, LIMIT and FOR UPDATE.
     * @param isPlainSelect they belong to query itself, not to a SELECT * of it
     */
    private Statement.QuerySource parseQueryEnd(Statement.QuerySource query, boolean isPlainSelect) {
        int start = pos;
        int outerWindowCalls = windowCalls;
        List<Statement.OrderByItem> orderBy = new ArrayList<>();
        if (matchKeyword("ORDER")) {
            expectKeyword("BY");
            orderBy = parseOrderByItems();
        }
        boolean isOrderedByWindow = isPlainSelect && windowCalls != outerWindowCalls;
        if (isOrderedByWindow) {
            windowCalls = outerWindowCalls;
        }

        Expr limit = null;
        Expr offset = null;
        while (true) {
            if (matchKeyword("LIMIT")) {
                limit = parseExpression();
            } else if (matchKeyword("OFFSET")) {
                offset = parseExpression();
                matchKeyword("ROWS");
                matchKeyword("ROW");
            } else if (matchKeyword("FETCH")) {
                if (!matchKeyword("FIRST")) {
                    expectKeyword("NEXT");
                }
                limit = peek().isKeyword("ROW") || peek().isKeyword("ROWS")
                        ? new Expr.Literal(Value.ofInt(1))
                        : parseExpression();
                matchKeyword("ROWS");
                matchKeyword("ROW");
                matchKeyword("ONLY");
            } else {
                break;
            }
        }

        boolean forUpdate = false;
        Statement.LockWait lockWait = Statement.LockWait.DEFAULT;
        if (matchKeyword("FOR")) {
            if (matchKeyword("UPDATE")) {
                forUpdate = true;
                if (matchKeyword("NOWAIT")) {
                    lockWait = new Statement.LockWait(0, false);
                } else if (matchKeyword("SKIP")) {
                    expectKeyword("LOCKED");
                    lockWait = new Statement.LockWait(0, true);
                } else if (matchKeyword("WAIT")) {
                    BigDecimal seconds = decimalLiteral(expect(TokenType.NUMBER).text());
                    lockWait = new Statement.LockWait(
                            seconds.min(BigDecimal.valueOf(Integer.MAX_VALUE)).movePointRight(9).longValue(), false);
                }
            } else {
                matchKeyword("SHARE");
            }
        }

        if (pos == start) {
            return query;
        }
        expectNoWindowSince(outerWindowCalls);
        if (!isPlainSelect) {
            return Statement.SelectStmt.ofAll(query, orderBy, limit, offset, forUpdate, lockWait);
        }
        Statement.SelectStmt s = (Statement.SelectStmt) query;
        return new Statement.SelectStmt(s.distinct(), s.items(), s.from(), s.joins(), s.where(), s.groupBy(), s.having(), orderBy,
                limit, offset, forUpdate, lockWait, s.hasWindow() || isOrderedByWindow);
    }

    private List<Statement.OrderByItem> parseOrderByItems() {
        List<Statement.OrderByItem> items = new ArrayList<>();
        do {
            Expr expr = parseExpression();
            boolean asc = !matchKeyword("DESC");
            if (asc) {
                matchKeyword("ASC");
            }
            Boolean nullsFirst = null;
            if (matchKeyword("NULLS")) {
                if (matchKeyword("FIRST")) {
                    nullsFirst = Boolean.TRUE;
                } else if (matchKeyword("LAST")) {
                    nullsFirst = Boolean.FALSE;
                }
            }
            items.add(new Statement.OrderByItem(expr, asc, nullsFirst));
        } while (match(TokenType.COMMA));
        return items;
    }

    /** @return true at NATURAL or FULL in front of a join, where they are no alias */
    private boolean isUnsupportedJoin() {
        boolean isNatural = peek().isKeyword("NATURAL");
        if (!isNatural && !peek().isKeyword("FULL")) {
            return false;
        }
        Token next = peekAt(1);
        return next.isKeyword("JOIN") || (isNatural
                ? next.isKeyword("INNER") || next.isKeyword("LEFT") || next.isKeyword("RIGHT") || next.isKeyword("FULL")
                : next.isKeyword("OUTER"));
    }

    private boolean isJoinStart() {
        return peek().isKeyword("JOIN")
                || peek().isKeyword("INNER")
                || peek().isKeyword("LEFT")
                || peek().isKeyword("RIGHT")
                || peek().isKeyword("CROSS");
    }

    private Statement.JoinClause parseJoinClause() {
        Statement.JoinType joinType = Statement.JoinType.INNER;
        if (matchKeyword("INNER")) {
            expectKeyword("JOIN");
            joinType = Statement.JoinType.INNER;
        } else if (matchKeyword("LEFT")) {
            matchKeyword("OUTER");
            expectKeyword("JOIN");
            joinType = Statement.JoinType.LEFT;
        } else if (matchKeyword("RIGHT")) {
            matchKeyword("OUTER");
            expectKeyword("JOIN");
            joinType = Statement.JoinType.RIGHT;
        } else if (matchKeyword("CROSS")) {
            expectKeyword("JOIN");
            joinType = Statement.JoinType.CROSS;
        } else {
            expectKeyword("JOIN");
        }
        Statement.TableRef table = parseTableRef();
        Expr on = null;
        if (matchKeyword("ON")) {
            if (joinType == Statement.JoinType.CROSS) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "CROSS JOIN takes no ON condition");
            }
            on = parseExpression();
        }
        return new Statement.JoinClause(joinType, table, on);
    }

    private Statement.TableRef parseTableRef() {
        if (check(TokenType.LPAREN)) {
            return parseDerivedTable();
        }
        if (peek().isKeyword("LATERAL") && peekAt(1).type() == TokenType.LPAREN) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "LATERAL is not supported");
        }
        String tableName = parseObjectName();
        String alias = parseOptionalTableAlias();
        return new Statement.TableRef(tableName, alias, hasRowId);
    }

    private Statement.TableRef parseDerivedTable() {
        expect(TokenType.LPAREN);
        descend();
        Statement.QuerySource source;
        try {
            source = matchKeyword("VALUES") ? new Statement.RowValues(parseRowValues()) : parseCombinedQuery();
        } finally {
            depth--;
        }
        expect(TokenType.RPAREN);
        String alias = parseOptionalTableAlias();
        List<String> columns = alias != null && check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
        return new Statement.TableRef("", alias == null ? "" : alias, source, columns);
    }

    private List<List<Expr>> parseRowValues() {
        List<List<Expr>> rows = new ArrayList<>();
        do {
            expect(TokenType.LPAREN);
            List<Expr> row = new ArrayList<>();
            do {
                row.add(parseExpression());
            } while (match(TokenType.COMMA));
            expect(TokenType.RPAREN);
            rows.add(row);
            if (row.size() != rows.get(0).size()) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Rows of VALUES have " + rows.get(0).size() + " and " + row.size() + " columns");
            }
        } while (match(TokenType.COMMA));
        return rows;
    }

    private Statement.UpdateStmt parseUpdate() {
        expectKeyword("UPDATE");
        String tableName = parseObjectName();
        String alias = null;
        if (!peek().isKeyword("SET")) {
            alias = parseOptionalTableAlias();
        }
        List<Statement.SetClause> assignments = parseSet(null);
        Expr where = null;
        if (matchKeyword("WHERE")) {
            where = parseExpression();
        }
        return new Statement.UpdateStmt(tableName, alias, assignments, where, hasRowId);
    }

    /** @param target the only qualifier a column may have, null to take any */
    private List<Statement.SetClause> parseSet(String target) {
        expectKeyword("SET");
        List<Statement.SetClause> assignments = new ArrayList<>();
        do {
            String colName = expectIdentifier();
            if (match(TokenType.DOT)) {
                if (target != null && !target.equalsIgnoreCase(colName)) {
                    throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "SET must name columns of " + target + ", not of " + colName);
                }
                colName = expectIdentifier();
            }
            expect(TokenType.EQ);
            assignments.add(new Statement.SetClause(colName, parseExpression()));
        } while (match(TokenType.COMMA));
        return assignments;
    }

    private Statement.MergeStmt parseMerge() {
        expectKeyword("MERGE");
        expectKeyword("INTO");
        String tableName = parseObjectName();
        String alias = peek().isKeyword("USING") ? null : parseOptionalTableAlias();
        expectKeyword("USING");
        Statement.TableRef source = parseTableRef();
        expectKeyword("ON");
        Expr on = parseExpression();
        List<Statement.MergeAction> actions = new ArrayList<>();
        do {
            expectKeyword("WHEN");
            boolean isMatched = !matchKeyword("NOT");
            expectKeyword("MATCHED");
            Expr condition = matchKeyword("AND") ? parseExpression() : null;
            expectKeyword("THEN");
            if (!isMatched) {
                expectKeyword("INSERT");
                List<String> columns = check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
                expectKeyword("VALUES");
                expect(TokenType.LPAREN);
                List<Expr> values = new ArrayList<>();
                do {
                    values.add(parseExpression());
                } while (match(TokenType.COMMA));
                expect(TokenType.RPAREN);
                actions.add(new Statement.MergeAction(Statement.MergeAction.Kind.INSERT, condition, List.of(), columns, values));
            } else if (matchKeyword("DELETE")) {
                actions.add(new Statement.MergeAction(Statement.MergeAction.Kind.DELETE, condition, List.of(), List.of(), List.of()));
            } else {
                expectKeyword("UPDATE");
                List<Statement.SetClause> sets = parseSet(alias == null ? tableName : alias);
                actions.add(new Statement.MergeAction(Statement.MergeAction.Kind.UPDATE, condition, sets, List.of(), List.of()));
            }
        } while (peek().isKeyword("WHEN"));
        return new Statement.MergeStmt(tableName, alias, source, on, actions);
    }

    private Statement.DeleteStmt parseDelete() {
        expectKeyword("DELETE");
        expectKeyword("FROM");
        String tableName = parseObjectName();
        String alias = null;
        if (!peek().isKeyword("WHERE") && peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
            alias = parseOptionalTableAlias();
        }
        Expr where = null;
        if (matchKeyword("WHERE")) {
            where = parseExpression();
        }
        return new Statement.DeleteStmt(tableName, alias, where, hasRowId);
    }

    private Expr parseExpression() {
        descend();
        try {
            return parseOr();
        } finally {
            depth--;
        }
    }

    /** @throws SeonSqlException 54001 past MAX_DEPTH nested parentheses, subqueries, NOT or sign operators */
    private void descend() {
        if (++depth > MAX_DEPTH) {
            depth--;
            throw new SeonSqlException(SqlState.STATEMENT_TOO_COMPLEX, "Expression nested deeper than " + MAX_DEPTH + " levels");
        }
    }

    private Expr parseOr() {
        Expr left = parseAnd();
        while (matchKeyword("OR")) {
            Expr right = parseAnd();
            left = new Expr.Binary("OR", left, right);
        }
        return left;
    }

    private Expr parseAnd() {
        Expr left = parseNot();
        while (matchKeyword("AND")) {
            Expr right = parseNot();
            left = new Expr.Binary("AND", left, right);
        }
        return left;
    }

    private Expr parseNot() {
        if (matchKeyword("NOT")) {
            descend();
            try {
                return new Expr.Unary("NOT", parseNot());
            } finally {
                depth--;
            }
        }
        return parseComparison();
    }

    private Expr parseComparison() {
        int nextValuesBefore = nextValueCalls;
        long start = pos + repeated;
        Expr left = parseAdditive();
        if (left instanceof Expr.Row row) {
            Expr result = parseRowComparison(row, start);
            if (nextValueCalls != nextValuesBefore) {
                // the comparisons it is written out as may evaluate a value twice
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "NEXT VALUE FOR is not supported next to a row value");
            }
            return result;
        }

        if (matchKeyword("IS")) {
            boolean negated = matchKeyword("NOT");
            if (matchKeyword("NULL")) {
                return new Expr.IsNull(left, negated);
            }
            if (matchKeyword("TRUE")) {
                return new Expr.IsTruth(left, true, negated);
            }
            if (matchKeyword("FALSE")) {
                return new Expr.IsTruth(left, false, negated);
            }
            if (matchKeyword("UNKNOWN")) {
                return new Expr.IsNull(left, negated);
            }
            if (matchKeyword("DISTINCT")) {
                expectKeyword("FROM");
                return new Expr.Binary(negated ? "IS NOT DISTINCT FROM" : "IS DISTINCT FROM", left, scalar(parseAdditive()));
            }
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected NULL/TRUE/FALSE/UNKNOWN/DISTINCT FROM after IS");
        }

        boolean negated = false;
        int savedPos = pos;
        if (matchKeyword("NOT")) {
            negated = true;
        }

        if (matchKeyword("IN")) {
            if (isQueryInParens(0)) {
                return new Expr.InSubquery(left, parseSubquery(1), negated);
            }
            expect(TokenType.LPAREN);
            List<Expr> list = new ArrayList<>();
            if (!check(TokenType.RPAREN)) {
                do {
                    list.add(parseExpression());
                } while (match(TokenType.COMMA));
            }
            expect(TokenType.RPAREN);
            return new Expr.InList(left, list, negated);
        }

        if (matchKeyword("BETWEEN")) {
            Expr low = scalar(parseAdditive());
            expectKeyword("AND");
            Expr high = scalar(parseAdditive());
            return new Expr.Between(left, low, high, negated);
        }

        if (matchKeyword("LIKE") || matchKeyword("ILIKE")) {
            boolean ci = tokens.get(pos - 1).text().equalsIgnoreCase("ILIKE");
            Expr pattern = scalar(parseAdditive());
            Expr escape = null;
            if (matchKeyword("ESCAPE")) {
                escape = scalar(parseAdditive());
            }
            return new Expr.Like(left, pattern, escape, negated, ci);
        }

        if (negated) {
            pos = savedPos;
        }

        String op = matchComparison();
        if (op == null) {
            return left;
        }
        boolean isAll = peek().isKeyword("ALL");
        if ((isAll || peek().isKeyword("ANY") || peek().isKeyword("SOME"))
                && isQueryInParens(1)) {
            advance();
            Statement.SelectStmt sub = parseSubquery(1);
            return op.equals(isAll ? "!=" : "=") ? new Expr.InSubquery(left, sub, isAll) : new Expr.Quantified(left, op, isAll, sub);
        }
        return new Expr.Binary(op, left, scalar(parseAdditive()));
    }

    /** @return the comparison operator that was read, with != for both ways to write it, or null when there is none */
    private String matchComparison() {
        TokenType t = peek().type();
        if (t != TokenType.EQ && t != TokenType.NEQ && t != TokenType.LT && t != TokenType.LTE && t != TokenType.GT && t != TokenType.GTE) {
            return null;
        }
        String op = advance().text();
        return "<>".equals(op) ? "!=" : op;
    }

    /** Reads a query in parentheses that has to return so many columns. */
    private Statement.SelectStmt parseSubquery(int columns) {
        expect(TokenType.LPAREN);
        Statement.SelectStmt sub = parseQuery();
        expect(TokenType.RPAREN);
        int found = columnCount(sub);
        if (found >= 0 && found != columns) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Subquery returns " + found + " columns, not " + columns);
        }
        return sub;
    }

    /** @return the number of columns of query, or -1 when that takes the columns of a table */
    private static int columnCount(Statement.QuerySource query) {
        return switch (query) {
            case Statement.RowValues values -> values.rows().get(0).size();
            case Statement.SetOperation operation ->
                    operation.inputs().stream().mapToInt(SqlParser::columnCount).filter(count -> count >= 0).findFirst().orElse(-1);
            case Statement.SelectStmt s when s.items().stream().noneMatch(Statement.SelectItem::allColumns) -> s.items().size();
            case Statement.SelectStmt s -> s.items().size() == 1 && s.joins().isEmpty() && s.from() != null && s.from().source() != null
                    ? columnCount(s.from().source()) : -1;
        };
    }

    /**
     * Tells a query with parentheses of its own, as in ((SELECT ...) UNION (SELECT ...)), from an expression like ((SELECT ...) + 1).
     * @param offset of an opening parenthesis from here
     */
    private boolean isQueryInParens(int offset) {
        int opened = 0;
        while (peekAt(offset + opened).type() == TokenType.LPAREN) {
            opened++;
        }
        if (opened < 2 || !peekAt(offset + opened).isKeyword("SELECT")) {
            return opened == 1 && peekAt(offset + 1).isKeyword("SELECT");
        }
        int level = opened;
        for (int i = offset + opened; opened > 1; i++) {
            TokenType type = peekAt(i).type();
            if (type == TokenType.EOF) {
                return false;
            }
            level += type == TokenType.LPAREN ? 1 : type == TokenType.RPAREN ? -1 : 0;
            if (level < opened) {
                opened = level;
                if (peekAt(i + 1).type() != TokenType.RPAREN && !isQueryContinued(peekAt(i + 1))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isQueryContinued(Token t) {
        return t.isKeyword("UNION") || t.isKeyword("INTERSECT") || t.isKeyword("EXCEPT") || t.isKeyword("ORDER")
                || t.isKeyword("LIMIT") || t.isKeyword("OFFSET") || t.isKeyword("FETCH");
    }

    /** @throws SeonSqlException 42000 for a row value where only a single value makes sense */
    private static Expr scalar(Expr expr) {
        if (expr instanceof Expr.Row) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "A row value can only be compared with another one or looked up with IN");
        }
        return expr;
    }

    /**
     * Reads what follows a row value and writes it out as comparisons of the single values, except for IN (SELECT ...).
     * @param start pos + repeated in front of left
     */
    private Expr parseRowComparison(Expr.Row left, long start) {
        long leftSize = pos + repeated - start;
        boolean negated = matchKeyword("NOT");
        if (matchKeyword("IN")) {
            if (isQueryInParens(0)) {
                return new Expr.InSubquery(left, parseSubquery(left.items().size()), negated);
            }
            expect(TokenType.LPAREN);
            List<Expr> matches = new ArrayList<>();
            matches.add(compareRows("=", left, parseAdditive()));
            while (match(TokenType.COMMA)) {
                repeat(leftSize);
                matches.add(compareRows("=", left, parseAdditive()));
            }
            expect(TokenType.RPAREN);
            return negated ? new Expr.Unary("NOT", anyOf(matches)) : anyOf(matches);
        }
        String op = negated ? null : matchComparison();
        if (op == null) {
            return scalar(left);
        }
        Expr right = parseAdditive();
        if (!"=".equals(op) && !"!=".equals(op)) {
            repeat(pos + repeated - start);
        }
        return compareRows(op, left, right);
    }

    /** Every row value inside of another one multiplies the size of the condition, so a short text could stand for a huge one. */
    private void repeat(long size) {
        repeated += size;
        if (repeated > (1 << 18) + 16L * tokens.size()) {
            throw new SeonSqlException(SqlState.STATEMENT_TOO_COMPLEX,
                    "Row values are compared inside of other row values too often; compare their columns one by one");
        }
    }

    /** Compares from the first column on; a later one only counts where all before it are equal. */
    private static Expr compareRows(String op, Expr.Row left, Expr other) {
        int last = left.items().size() - 1;
        if (!(other instanceof Expr.Row right) || right.items().size() != last + 1) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected a row value of " + (last + 1) + " columns");
        }
        Expr result = new Expr.Binary(op, left.items().get(last), right.items().get(last));
        for (int i = last - 1; i >= 0; i--) {
            Expr a = left.items().get(i);
            Expr b = right.items().get(i);
            result = switch (op) {
                case "=" -> new Expr.Binary("AND", new Expr.Binary("=", a, b), result);
                case "!=" -> new Expr.Binary("OR", new Expr.Binary("!=", a, b), result);
                default -> new Expr.Binary("OR", new Expr.Binary(op.substring(0, 1), a, b),
                        new Expr.Binary("AND", new Expr.Binary("=", a, b), result));
            };
        }
        return result;
    }

    /** Halves the list instead of chaining it, so that a long IN list does not nest deeply. */
    public static Expr anyOf(List<Expr> conditions) {
        int half = conditions.size() / 2;
        return half == 0 ? conditions.get(0) : new Expr.Binary("OR", anyOf(conditions.subList(0, half)),
                anyOf(conditions.subList(half, conditions.size())));
    }

    private Expr parseAdditive() {
        Expr left = parseMultiplicative();
        while (check(TokenType.PLUS) || check(TokenType.MINUS) || check(TokenType.CONCAT)) {
            String op = advance().text();
            Expr right = parseMultiplicative();
            left = new Expr.Binary(op, scalar(left), scalar(right));
        }
        return left;
    }

    private Expr parseMultiplicative() {
        Expr left = parseUnary();
        while (check(TokenType.STAR) || check(TokenType.SLASH) || check(TokenType.PERCENT)) {
            String op = advance().text();
            Expr right = parseUnary();
            left = new Expr.Binary(op, scalar(left), scalar(right));
        }
        return left;
    }

    private Expr parseUnary() {
        boolean minus = match(TokenType.MINUS);
        if (!minus && !match(TokenType.PLUS)) {
            return parsePrimary();
        }
        descend();
        try {
            Expr operand = scalar(parseUnary());
            return minus ? new Expr.Unary("-", operand) : operand;
        } finally {
            depth--;
        }
    }

    private Expr parsePrimary() {
        Token t = peek();

        if (t.type() == TokenType.NUMBER) {
            advance();
            String txt = t.text();
            if (txt.contains(".") || txt.contains("e") || txt.contains("E")) {
                return new Expr.Literal(Value.ofDecimal(decimalLiteral(txt)));
            }
            long lv;
            try {
                lv = Long.parseLong(txt);
            } catch (NumberFormatException e) {
                return new Expr.Literal(Value.ofDecimal(decimalLiteral(txt)));
            }
            if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                return new Expr.Literal(Value.ofInt((int) lv));
            }
            return new Expr.Literal(Value.ofBigInt(lv));
        }

        if (t.type() == TokenType.STRING) {
            advance();
            return new Expr.Literal(Value.ofVarchar(t.text()));
        }

        if (t.type() == TokenType.PARAM) {
            advance();
            if ("?".equals(t.text())) {
                paramCounter++;
                return new Expr.Parameter(paramCounter);
            }
            return new Expr.Parameter(paramIndex(t.text()));
        }

        if (check(TokenType.LPAREN)) {
            boolean isQuery = isQueryInParens(0);
            advance();
            if (isQuery) {
                Statement.SelectStmt sub = parseQuery();
                expect(TokenType.RPAREN);
                return new Expr.ScalarSubquery(sub);
            }
            Expr inner = parseExpression();
            if (!check(TokenType.COMMA)) {
                expect(TokenType.RPAREN);
                return inner;
            }
            List<Expr> items = new ArrayList<>();
            items.add(inner);
            while (match(TokenType.COMMA)) {
                items.add(parseExpression());
            }
            expect(TokenType.RPAREN);
            return new Expr.Row(items);
        }

        if (matchKeyword("NULL")) {
            return new Expr.Literal(Value.NULL);
        }

        if (matchKeyword("TRUE")) {
            return new Expr.Literal(Value.ofBoolean(true));
        }

        if (matchKeyword("FALSE")) {
            return new Expr.Literal(Value.ofBoolean(false));
        }

        if (matchKeyword("DEFAULT")) {
            return new Expr.DefaultExpr();
        }

        if (matchKeyword("EXISTS")) {
            expect(TokenType.LPAREN);
            Statement.SelectStmt sub = parseQuery();
            expect(TokenType.RPAREN);
            return new Expr.ExistsSubquery(sub, false);
        }

        if (matchKeyword("CASE")) {
            return parseCase();
        }

        if (matchKeyword("CAST")) {
            expect(TokenType.LPAREN);
            Expr inner = parseExpression();
            expectKeyword("AS");
            ParsedType target = parseDataType();
            expect(TokenType.RPAREN);
            return new Expr.CastExpr(inner, target.type, target.length, target.precision, target.scale);
        }

        if (t.isKeyword("NEXT") && peekAt(1).isKeyword("VALUE") && peekAt(2).isKeyword("FOR")) {
            advance();
            advance();
            advance();
            nextValueCalls++;
            String seqName = parseObjectName();
            return new Expr.NextValueExpr(seqName);
        }

        if (matchKeyword("CURRENT_TIMESTAMP") || matchKeyword("LOCALTIMESTAMP")) {
            if (check(TokenType.LPAREN)) {
                skipBalancedParens();
            }
            return new Expr.FunctionCall("CURRENT_TIMESTAMP", List.of(), false, false);
        }

        if (matchKeyword("CURRENT_DATE")) {
            return new Expr.FunctionCall("CURRENT_DATE", List.of(), false, false);
        }

        if (t.type() == TokenType.IDENTIFIER) {
            String ident = advance().text();
            if (match(TokenType.LPAREN)) {
                return parseCall(ident.toUpperCase());
            }
            if (check(TokenType.STRING)) {
                if (t.isKeyword("DATE") || t.isKeyword("TIMESTAMP")) {
                    return parseDateLiteral(t.isKeyword("DATE"));
                }
                if (t.isKeyword("TIME")) {
                    return new Expr.Literal(Value.coerce(Value.ofVarchar(advance().text()), DataType.TIME));
                }
                if (t.isKeyword("X")) {
                    String digits = advance().text();
                    try {
                        return new Expr.Literal(Value.ofOwnBytes(HexFormat.of().parseHex(digits)));
                    } catch (IllegalArgumentException e) {
                        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Not hexadecimal bytes: " + digits, e);
                    }
                }
            }
            if (match(TokenType.DOT)) {
                String col = expectIdentifier();
                return new Expr.ColumnRef(ident, col);
            }
            if (t.isKeyword("LOCALTIME") || t.isKeyword("CURRENT_TIME")) {
                return new Expr.FunctionCall("CURRENT_TIME", List.of(), false, false);
            }
            return new Expr.ColumnRef(null, ident);
        }

        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected token in expression: " + t.text());
    }

    /** @throws SeonSqlException 22P02 unless the text is an ISO date or timestamp that exists, so not for 02-30 */
    private Expr parseDateLiteral(boolean isDate) {
        String text = advance().text().trim();
        try {
            if (isDate) {
                return new Expr.Literal(Value.ofDate(LocalDate.parse(text)));
            }
            return new Expr.Literal(Value.ofTimestamp(text.length() == 10
                    ? LocalDate.parse(text).atStartOfDay() : LocalDateTime.parse(text.replace(' ', 'T'))));
        } catch (DateTimeException e) {
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Not a " + (isDate ? "date: " : "timestamp: ") + text, e);
        }
    }

    /** Reads the arguments of a function, some of which have words instead of commas between them. */
    private Expr parseCall(String name) {
        int outerWindowCalls = windowCalls;
        if (match(TokenType.STAR)) {
            expect(TokenType.RPAREN);
            return parseCallRest(new Expr.FunctionCall(name, List.of(), false, true), outerWindowCalls);
        }
        if ("TRIM".equals(name)) {
            return parseTrim();
        }
        boolean distinct = matchKeyword("DISTINCT");
        String function = name;
        List<Expr> args = new ArrayList<>();
        List<String> words = List.of();
        switch (name) {
            case "SUBSTRING" -> words = List.of("FROM", "FOR");
            case "OVERLAY" -> words = List.of("PLACING", "FROM", "FOR");
            case "POSITION" -> {
                function = "LOCATE";
                args.add(scalar(parseAdditive()));
                expectKeyword("IN");
            }
            case "EXTRACT" -> {
                args.add(new Expr.Literal(Value.ofVarchar(advance().text())));
                expectKeyword("FROM");
            }
            case "DATEADD", "DATEDIFF", "TIMESTAMPADD", "TIMESTAMPDIFF" -> {
                args.add(new Expr.Literal(Value.ofVarchar(advance().text())));
                expect(TokenType.COMMA);
            }
            default -> {
            }
        }
        if (!check(TokenType.RPAREN)) {
            do {
                args.add(parseExpression());
            } while (match(TokenType.COMMA) || (args.size() <= words.size() && matchKeyword(words.get(args.size() - 1))));
        }
        expect(TokenType.RPAREN);
        return parseCallRest(new Expr.FunctionCall(function, args, distinct, false), outerWindowCalls);
    }

    /** Reads the arguments of TRIM; one side only is LTRIM or RTRIM, and the characters to remove become the last argument. */
    private Expr parseTrim() {
        TokenType next = peekAt(1).type();
        boolean isSideNamed = next == TokenType.IDENTIFIER || next == TokenType.STRING || next == TokenType.PARAM;
        String name = isSideNamed && matchKeyword("LEADING") ? "LTRIM" : isSideNamed && matchKeyword("TRAILING") ? "RTRIM" : "TRIM";
        if (isSideNamed && "TRIM".equals(name)) {
            matchKeyword("BOTH");
        }
        List<Expr> args = new ArrayList<>();
        if (!check(TokenType.RPAREN) && !peek().isKeyword("FROM")) {
            args.add(parseExpression());
        }
        if (matchKeyword("FROM")) {
            args.add(0, parseExpression());
        } else if (match(TokenType.COMMA)) {
            args.add(parseExpression());
        }
        expect(TokenType.RPAREN);
        return new Expr.FunctionCall(name, args, false, false);
    }

    /**
     * Reads WITHIN GROUP, FILTER and OVER behind the arguments of a function; gives calls without them back as they are.
     * @param outerWindowCalls the count before the arguments, which must not call a window function themselves
     */
    private Expr parseCallRest(Expr.FunctionCall call, int outerWindowCalls) {
        if (!call.isAggregate()) {
            return isOver() ? parseOver(call, List.of(), outerWindowCalls) : call;
        }
        boolean isList = "LISTAGG".equals(call.name());
        List<Expr> args = new ArrayList<>(call.args());
        if (call.star() ? !"COUNT".equals(call.name()) : args.size() != 1 && !(isList && args.size() == 2)) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, call.name() + " does not take "
                    + (call.star() ? "*" : args.size() + " arguments"));
        }
        if (isList && args.size() == 1) {
            args.add(new Expr.Literal(Value.ofVarchar(",")));
        }
        List<Statement.OrderByItem> orderBy = List.of();
        if (isList && peek().isKeyword("WITHIN") && peekAt(1).isKeyword("GROUP")) {
            advance();
            advance();
            expect(TokenType.LPAREN);
            expectKeyword("ORDER");
            expectKeyword("BY");
            orderBy = parseOrderByItems();
            expect(TokenType.RPAREN);
        }
        boolean isRowCount = call.star();
        if (peek().isKeyword("FILTER") && peekAt(1).type() == TokenType.LPAREN) {
            advance();
            advance();
            expectKeyword("WHERE");
            Expr counted = isRowCount ? new Expr.Literal(Value.ofInt(1)) : args.remove(0);
            args.add(0, new Expr.CaseExpr(null, List.of(new Expr.WhenClause(parseExpression(), counted)), null));
            expect(TokenType.RPAREN);
            isRowCount = false;
        }
        Expr.FunctionCall complete = new Expr.FunctionCall(call.name(), args, call.distinct(), isRowCount);
        if (isOver()) {
            return parseOver(complete, orderBy, outerWindowCalls);
        }
        expectNoWindowWithin(call, outerWindowCalls);
        return orderBy.isEmpty() ? complete : new Expr.OrderedCall(complete, orderBy);
    }

    /** @return true behind a call that goes on with OVER, which is an alias when no parenthesis follows */
    private boolean isOver() {
        return peek().isKeyword("OVER") && peekAt(1).type() == TokenType.LPAREN;
    }

    private void expectNoWindowWithin(Expr.FunctionCall call, int outerWindowCalls) {
        if (windowCalls != outerWindowCalls) {
            throw new SeonSqlException(SqlState.GROUPING_ERROR, call.name() + " cannot take the result of a window function");
        }
    }

    private Expr parseOver(Expr.FunctionCall call, List<Statement.OrderByItem> listOrder, int outerWindowCalls) {
        int count = call.args().size();
        boolean isKnown = switch (call.name()) {
            case "ROW_NUMBER", "RANK", "DENSE_RANK", "PERCENT_RANK", "CUME_DIST" -> count == 0;
            case "NTILE", "FIRST_VALUE", "LAST_VALUE" -> count == 1;
            case "NTH_VALUE" -> count == 2;
            case "LAG", "LEAD" -> count >= 1 && count <= 3;
            default -> call.isAggregate();
        };
        if (!isKnown || !call.isAggregate() && (call.star() || call.distinct())) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Not a window function: " + call.name() + " with "
                    + (call.star() ? "*" : count + " arguments"));
        }
        advance();
        expect(TokenType.LPAREN);
        List<Expr> partitionBy = new ArrayList<>();
        if (matchKeyword("PARTITION")) {
            expectKeyword("BY");
            do {
                partitionBy.add(parseExpression());
            } while (match(TokenType.COMMA));
        }
        List<Statement.OrderByItem> orderBy = List.of();
        if (matchKeyword("ORDER")) {
            expectKeyword("BY");
            orderBy = parseOrderByItems();
        }
        Expr.Frame frame = parseFrame();
        expect(TokenType.RPAREN);
        expectNoWindowWithin(call, outerWindowCalls);
        windowCalls++;
        return new Expr.WindowCall(call, listOrder, partitionBy, orderBy, frame);
    }

    /** @throws SeonSqlException 0A000 for GROUPS, EXCLUDE and RANGE with a distance */
    private Expr.Frame parseFrame() {
        Expr.Frame frame = Expr.Frame.DEFAULT;
        boolean isRows = matchKeyword("ROWS");
        if (isRows || matchKeyword("RANGE")) {
            boolean hasEnd = matchKeyword("BETWEEN");
            Expr.FrameBound start = parseFrameBound(isRows);
            Expr.FrameBound end = Expr.FrameBound.CURRENT_ROW;
            if (hasEnd) {
                expectKeyword("AND");
                end = parseFrameBound(isRows);
            }
            if (start.side() == 2 || end.side() == -2 || start.side() > end.side()) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "The window frame ends before it starts");
            }
            frame = new Expr.Frame(isRows, start, end);
        }
        if (peek().isKeyword("GROUPS") || peek().isKeyword("EXCLUDE")) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, peek().text() + " is not supported in a window frame");
        }
        return frame;
    }

    private Expr.FrameBound parseFrameBound(boolean isRows) {
        if (matchKeyword("CURRENT")) {
            expectKeyword("ROW");
            return Expr.FrameBound.CURRENT_ROW;
        }
        Expr offset = matchKeyword("UNBOUNDED") ? null : parseAdditive();
        boolean isPreceding = matchKeyword("PRECEDING");
        if (!isPreceding) {
            expectKeyword("FOLLOWING");
        }
        if (offset != null && !isRows) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "RANGE with a distance is not supported in a window frame");
        }
        int distance = offset == null ? 2 : 1;
        return new Expr.FrameBound(isPreceding ? -distance : distance, offset);
    }

    private Expr parseCase() {
        Expr operand = null;
        if (!peek().isKeyword("WHEN")) {
            operand = parseExpression();
        }
        List<Expr.WhenClause> whens = new ArrayList<>();
        while (matchKeyword("WHEN")) {
            Expr cond = parseExpression();
            expectKeyword("THEN");
            Expr res = parseExpression();
            whens.add(new Expr.WhenClause(cond, res));
        }
        Expr elseExpr = null;
        if (matchKeyword("ELSE")) {
            elseExpr = parseExpression();
        }
        expectKeyword("END");
        return new Expr.CaseExpr(operand, whens, elseExpr);
    }

    /** Reads name, schema.name or catalog.schema.name; there is one catalog and schema, so the qualifiers are ignored. */
    private String parseObjectName() {
        String name = expectIdentifier();
        for (int qualifiers = 0; qualifiers < 2 && match(TokenType.DOT); qualifiers++) {
            name = expectIdentifier();
        }
        return name;
    }

    private String parseOptionalAlias() {
        if (matchKeyword("AS")) {
            return expectIdentifier();
        }
        if (check(TokenType.IDENTIFIER) && !isClauseKeyword(peek())) {
            return advance().text();
        }
        return null;
    }

    private String parseOptionalTableAlias() {
        if (matchKeyword("AS")) {
            return expectIdentifier();
        }
        if (check(TokenType.IDENTIFIER) && !isTableAliasStopKeyword(peek()) && !isUnsupportedJoin()) {
            return advance().text();
        }
        return null;
    }

    private boolean isClauseKeyword(Token t) {
        if (t.quoted()) {
            return false;
        }
        String u = t.text().toUpperCase();
        return switch (u) {
            case "FROM", "WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "FETCH",
                 "JOIN", "INNER", "LEFT", "RIGHT", "CROSS", "ON", "SET", "VALUES", "INTO",
                 "UNION", "INTERSECT", "EXCEPT", "FOR" -> true;
            default -> false;
        };
    }

    private boolean isTableAliasStopKeyword(Token t) {
        return isClauseKeyword(t);
    }

    private List<String> parseIdentifierListInParens() {
        expect(TokenType.LPAREN);
        List<String> list = new ArrayList<>();
        if (!check(TokenType.RPAREN)) {
            do {
                list.add(expectIdentifier());
            } while (match(TokenType.COMMA));
        }
        expect(TokenType.RPAREN);
        return list;
    }

    private void skipBalancedParens() {
        expect(TokenType.LPAREN);
        int depth = 1;
        while (depth > 0 && !check(TokenType.EOF)) {
            Token tok = advance();
            if (tok.type() == TokenType.LPAREN) {
                depth++;
            } else if (tok.type() == TokenType.RPAREN) {
                depth--;
            }
        }
    }

    private Token peek() {
        return tokens.get(pos);
    }

    private Token peekAt(int offset) {
        int idx = pos + offset;
        if (idx >= tokens.size()) {
            return tokens.get(tokens.size() - 1);
        }
        return tokens.get(idx);
    }

    private Token advance() {
        Token t = tokens.get(pos);
        if (pos < tokens.size() - 1) {
            pos++;
        }
        return t;
    }

    private boolean check(TokenType type) {
        return peek().type() == type;
    }

    private boolean match(TokenType type) {
        if (check(type)) {
            advance();
            return true;
        }
        return false;
    }

    private Token expect(TokenType type) {
        if (!check(type)) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected " + type + " but found '" + peek().text() + "'");
        }
        return advance();
    }

    private boolean matchKeyword(String kw) {
        if (peek().isKeyword(kw)) {
            advance();
            return true;
        }
        return false;
    }

    private void expectKeyword(String kw) {
        if (!matchKeyword(kw)) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected keyword '" + kw + "' but found '" + peek().text() + "'");
        }
    }

    private String expectIdentifier() {
        Token t = peek();
        if (t.type() == TokenType.IDENTIFIER) {
            advance();
            return t.text();
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected identifier but found '" + t.text() + "'");
    }

    private record ParsedType(DataType type, boolean serial, int length, int precision, int scale) {
    }
}

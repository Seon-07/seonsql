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
import java.util.ArrayList;
import java.util.List;

public final class SqlParser {
    private final String sql;
    private final List<Token> tokens;
    private static final int MAX_DEPTH = 200;

    private int pos;
    private int paramCounter;
    private int depth;

    public SqlParser(String sql) {
        this.sql = sql;
        this.tokens = new SqlLexer(sql).tokenize();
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
        if (peek().isKeyword("SELECT")) {
            return parseSelect();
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
            return new Statement.TransactionStmt(Statement.TransactionStmt.TxAction.ROLLBACK);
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
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unsupported or invalid SQL statement near: " + peek().text());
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
            return parseCreateTable();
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

    private Statement.CreateTableStmt parseCreateTable() {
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

        return new Statement.CreateTableStmt(tableName, ifNotExists, columns, primaryKeyColumns, foreignKeys, uniqueConstraints, checks);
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
        } else if ("CHARACTER".equals(first) && matchKeyword("VARYING")) {
            full = "CHARACTER VARYING";
        }

        // 0 = unbounded; only character types with an explicit (n) are length-checked on assignment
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
                if (isCharacterType(full)) {
                    length = n1;
                }
            }
            expect(TokenType.RPAREN);
        }

        if ("TIMESTAMP".equals(full) || "TIME".equals(full)) {
            if (matchKeyword("WITH") || matchKeyword("WITHOUT")) {
                expectKeyword("TIME");
                expectKeyword("ZONE");
            }
        }

        DataType dataType = DataType.fromSqlName(full);
        return new ParsedType(dataType, serial, length, precision, scale);
    }

    private static boolean isCharacterType(String typeName) {
        return switch (typeName) {
            case "VARCHAR", "CHARACTER VARYING", "NVARCHAR", "CHAR", "CHARACTER", "NCHAR" -> true;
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
        if (check(TokenType.LPAREN)) {
            columns = parseIdentifierListInParens();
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

    private Statement.SelectStmt parseSelect() {
        expectKeyword("SELECT");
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

        List<Statement.OrderByItem> orderBy = new ArrayList<>();
        if (matchKeyword("ORDER")) {
            expectKeyword("BY");
            do {
                Expr expr = parseExpression();
                boolean asc = true;
                if (matchKeyword("ASC")) {
                    asc = true;
                } else if (matchKeyword("DESC")) {
                    asc = false;
                }
                Boolean nullsFirst = null;
                if (matchKeyword("NULLS")) {
                    if (matchKeyword("FIRST")) {
                        nullsFirst = Boolean.TRUE;
                    } else if (matchKeyword("LAST")) {
                        nullsFirst = Boolean.FALSE;
                    }
                }
                orderBy.add(new Statement.OrderByItem(expr, asc, nullsFirst));
            } while (match(TokenType.COMMA));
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

        return new Statement.SelectStmt(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset, forUpdate,
                lockWait);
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
            on = parseExpression();
        }
        return new Statement.JoinClause(joinType, table, on);
    }

    private Statement.TableRef parseTableRef() {
        String tableName = parseObjectName();
        String alias = parseOptionalTableAlias();
        return new Statement.TableRef(tableName, alias);
    }

    private Statement.UpdateStmt parseUpdate() {
        expectKeyword("UPDATE");
        String tableName = parseObjectName();
        String alias = null;
        if (!peek().isKeyword("SET")) {
            alias = parseOptionalTableAlias();
        }
        expectKeyword("SET");
        List<Statement.SetClause> assignments = new ArrayList<>();
        do {
            String colName = expectIdentifier();
            if (match(TokenType.DOT)) {
                colName = expectIdentifier();
            }
            expect(TokenType.EQ);
            Expr val = parseExpression();
            assignments.add(new Statement.SetClause(colName, val));
        } while (match(TokenType.COMMA));

        Expr where = null;
        if (matchKeyword("WHERE")) {
            where = parseExpression();
        }
        return new Statement.UpdateStmt(tableName, alias, assignments, where);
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
        return new Statement.DeleteStmt(tableName, alias, where);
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
        Expr left = parseAdditive();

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
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Expected NULL/TRUE/FALSE after IS");
        }

        boolean negated = false;
        int savedPos = pos;
        if (matchKeyword("NOT")) {
            negated = true;
        }

        if (matchKeyword("IN")) {
            expect(TokenType.LPAREN);
            if (peek().isKeyword("SELECT")) {
                Statement.SelectStmt sub = parseSelect();
                expect(TokenType.RPAREN);
                return new Expr.InSubquery(left, sub, negated);
            }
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
            Expr low = parseAdditive();
            expectKeyword("AND");
            Expr high = parseAdditive();
            return new Expr.Between(left, low, high, negated);
        }

        if (matchKeyword("LIKE") || matchKeyword("ILIKE")) {
            boolean ci = tokens.get(pos - 1).text().equalsIgnoreCase("ILIKE");
            Expr pattern = parseAdditive();
            Expr escape = null;
            if (matchKeyword("ESCAPE")) {
                escape = parseAdditive();
            }
            return new Expr.Like(left, pattern, escape, negated, ci);
        }

        if (negated) {
            pos = savedPos;
        }

        TokenType t = peek().type();
        if (t == TokenType.EQ || t == TokenType.NEQ || t == TokenType.LT || t == TokenType.LTE || t == TokenType.GT || t == TokenType.GTE) {
            String op = advance().text();
            if ("<>".equals(op)) {
                op = "!=";
            }
            Expr right = parseAdditive();
            return new Expr.Binary(op, left, right);
        }

        return left;
    }

    private Expr parseAdditive() {
        Expr left = parseMultiplicative();
        while (check(TokenType.PLUS) || check(TokenType.MINUS) || check(TokenType.CONCAT)) {
            String op = advance().text();
            Expr right = parseMultiplicative();
            left = new Expr.Binary(op, left, right);
        }
        return left;
    }

    private Expr parseMultiplicative() {
        Expr left = parseUnary();
        while (check(TokenType.STAR) || check(TokenType.SLASH) || check(TokenType.PERCENT)) {
            String op = advance().text();
            Expr right = parseUnary();
            left = new Expr.Binary(op, left, right);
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
            Expr operand = parseUnary();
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

        if (match(TokenType.LPAREN)) {
            if (peek().isKeyword("SELECT")) {
                Statement.SelectStmt sub = parseSelect();
                expect(TokenType.RPAREN);
                return new Expr.ScalarSubquery(sub);
            }
            Expr inner = parseExpression();
            expect(TokenType.RPAREN);
            return inner;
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
            Statement.SelectStmt sub = parseSelect();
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
            String seqName = parseObjectName();
            return new Expr.NextValueExpr(seqName);
        }

        if (matchKeyword("CURRENT_TIMESTAMP")) {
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
                if (match(TokenType.STAR)) {
                    expect(TokenType.RPAREN);
                    return new Expr.FunctionCall(ident.toUpperCase(), List.of(), false, true);
                }
                boolean distinct = matchKeyword("DISTINCT");
                List<Expr> args = new ArrayList<>();
                if (!check(TokenType.RPAREN)) {
                    do {
                        args.add(parseExpression());
                    } while (match(TokenType.COMMA));
                }
                expect(TokenType.RPAREN);
                return new Expr.FunctionCall(ident.toUpperCase(), args, distinct, false);
            }
            if (match(TokenType.DOT)) {
                String col = expectIdentifier();
                return new Expr.ColumnRef(ident, col);
            }
            return new Expr.ColumnRef(null, ident);
        }

        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected token in expression: " + t.text());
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
        if (check(TokenType.IDENTIFIER) && !isTableAliasStopKeyword(peek())) {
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
                 "UNION", "FOR" -> true;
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

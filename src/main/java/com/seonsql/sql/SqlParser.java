package com.seonsql.sql;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.catalog.ForeignKeyDefinition;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.sql.ast.Expr;
import com.seonsql.sql.ast.Statement;
import com.seonsql.type.DataType;
import com.seonsql.type.Value;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public final class SqlParser {
    private final List<Token> tokens;
    private int pos;
    private int paramCounter;

    public SqlParser(String sql) {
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
                    int idx = Integer.parseInt(t.text().substring(1));
                    if (idx > count) {
                        count = idx;
                    }
                }
            }
        }
        return count;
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
                    false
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
        List<List<String>> uniqueConstraints = new ArrayList<>();

        while (!check(TokenType.RPAREN) && !check(TokenType.EOF)) {
            if (isTableConstraintStart()) {
                parseTableConstraint(primaryKeyColumns, foreignKeys, uniqueConstraints);
            } else {
                ColumnDefinition col = parseColumnDefinition(primaryKeyColumns, foreignKeys);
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
                updated.add(isPk ? col.withPrimaryKey(true) : col);
            }
            columns = updated;
        }

        return new Statement.CreateTableStmt(tableName, ifNotExists, columns, primaryKeyColumns, foreignKeys, uniqueConstraints);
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
            List<List<String>> uniqueConstraints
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
            List<String> cols = parseIdentifierListInParens();
            uniqueConstraints.add(cols);
        } else if (matchKeyword("FOREIGN")) {
            expectKeyword("KEY");
            List<String> cols = parseIdentifierListInParens();
            expectKeyword("REFERENCES");
            String refTable = parseObjectName();
            List<String> refCols = check(TokenType.LPAREN) ? parseIdentifierListInParens() : List.of();
            skipReferentialActions();
            if (!cols.isEmpty()) {
                String refCol = refCols.isEmpty() ? "" : refCols.get(0);
                foreignKeys.add(new ForeignKeyDefinition(constraintName, cols.get(0), refTable, refCol));
            }
        } else if (matchKeyword("CHECK")) {
            skipBalancedParens();
        } else {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unknown table constraint near: " + peek().text());
        }
    }

    private ColumnDefinition parseColumnDefinition(List<String> primaryKeyColumns, List<ForeignKeyDefinition> foreignKeys) {
        String colName = expectIdentifier();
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
                skipBalancedParens();
            } else if (matchKeyword("REFERENCES")) {
                String refTable = parseObjectName();
                String refCol = "";
                if (check(TokenType.LPAREN)) {
                    List<String> refCols = parseIdentifierListInParens();
                    if (!refCols.isEmpty()) {
                        refCol = refCols.get(0);
                    }
                }
                skipReferentialActions();
                foreignKeys.add(new ForeignKeyDefinition(null, colName, refTable, refCol));
            } else if (matchKeyword("CONSTRAINT")) {
                expectIdentifier();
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

    private void skipReferentialActions() {
        while (peek().isKeyword("ON") || peek().isKeyword("DEFERRABLE") || peek().isKeyword("NOT")) {
            if (matchKeyword("ON")) {
                if (matchKeyword("DELETE") || matchKeyword("UPDATE")) {
                    if (matchKeyword("NO")) {
                        expectKeyword("ACTION");
                    } else if (matchKeyword("SET")) {
                        if (!matchKeyword("NULL")) {
                            expectKeyword("DEFAULT");
                        }
                    } else if (!matchKeyword("CASCADE")) {
                        expectKeyword("RESTRICT");
                    }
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

        int length = 255;
        int precision = 0;
        int scale = 0;

        if ("ENUM".equals(full)) {
            if (check(TokenType.LPAREN)) {
                skipBalancedParens();
            }
            return new ParsedType(DataType.VARCHAR, false, 255, 0, 0);
        }

        if (match(TokenType.LPAREN)) {
            Token firstNum = expect(TokenType.NUMBER);
            int n1 = Integer.parseInt(firstNum.text());
            if (match(TokenType.COMMA)) {
                Token secondNum = expect(TokenType.NUMBER);
                precision = n1;
                scale = Integer.parseInt(secondNum.text());
            } else {
                length = n1;
                precision = n1;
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
        long v = Long.parseLong(expect(TokenType.NUMBER).text());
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
            if (peek().isKeyword("CONSTRAINT") || peek().isKeyword("FOREIGN") || peek().isKeyword("UNIQUE") || peek().isKeyword("PRIMARY") || peek().isKeyword("CHECK")) {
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
                    skipReferentialActions();
                    String refCol = refCols.isEmpty() ? "" : refCols.get(0);
                    return new Statement.AlterTableStmt(
                            tableName,
                            ifExists,
                            Statement.AlterTableStmt.AlterAction.ADD_FOREIGN_KEY,
                            null,
                            new ForeignKeyDefinition(constraintName, cols.get(0), refTable, refCol),
                            List.of(),
                            constraintName,
                            null
                    );
                }
                if (matchKeyword("UNIQUE")) {
                    List<String> cols = parseIdentifierListInParens();
                    return new Statement.AlterTableStmt(
                            tableName,
                            ifExists,
                            Statement.AlterTableStmt.AlterAction.ADD_UNIQUE,
                            null,
                            null,
                            cols,
                            constraintName,
                            null
                    );
                }
                while (peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
                    advance();
                }
                return new Statement.AlterTableStmt(tableName, ifExists, Statement.AlterTableStmt.AlterAction.NOOP, null, null, List.of(), null, null);
            }
            matchKeyword("COLUMN");
            if (matchKeyword("IF")) {
                expectKeyword("NOT");
                expectKeyword("EXISTS");
            }
            ColumnDefinition col = parseColumnDefinition(new ArrayList<>(), new ArrayList<>());
            return new Statement.AlterTableStmt(tableName, ifExists, Statement.AlterTableStmt.AlterAction.ADD_COLUMN, col, null, List.of(), null, null);
        }
        if (matchKeyword("DROP")) {
            if (matchKeyword("CONSTRAINT")) {
                if (matchKeyword("IF")) {
                    expectKeyword("EXISTS");
                }
                String name = expectIdentifier();
                return new Statement.AlterTableStmt(tableName, ifExists, Statement.AlterTableStmt.AlterAction.DROP_CONSTRAINT, null, null, List.of(), null, name);
            }
            matchKeyword("COLUMN");
            if (matchKeyword("IF")) {
                expectKeyword("EXISTS");
            }
            String colName = expectIdentifier();
            return new Statement.AlterTableStmt(tableName, ifExists, Statement.AlterTableStmt.AlterAction.DROP_COLUMN, null, null, List.of(), null, colName);
        }
        while (peek().type() != TokenType.EOF && peek().type() != TokenType.SEMICOLON) {
            advance();
        }
        return new Statement.AlterTableStmt(tableName, ifExists, Statement.AlterTableStmt.AlterAction.NOOP, null, null, List.of(), null, null);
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
                limit = parseExpression();
                matchKeyword("ROWS");
                matchKeyword("ROW");
                matchKeyword("ONLY");
            } else {
                break;
            }
        }

        boolean forUpdate = false;
        if (matchKeyword("FOR")) {
            if (matchKeyword("UPDATE")) {
                forUpdate = true;
                matchKeyword("NOWAIT");
                if (matchKeyword("SKIP")) {
                    matchKeyword("LOCKED");
                }
                if (matchKeyword("WAIT")) {
                    if (check(TokenType.NUMBER)) {
                        advance();
                    }
                }
            } else {
                matchKeyword("SHARE");
            }
        }

        return new Statement.SelectStmt(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset, forUpdate);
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
        return parseOr();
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
            return new Expr.Unary("NOT", parseNot());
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
                Expr eq = new Expr.Binary("=", left, new Expr.Literal(Value.ofBoolean(true)));
                return negated ? new Expr.Unary("NOT", eq) : eq;
            }
            if (matchKeyword("FALSE")) {
                Expr eq = new Expr.Binary("=", left, new Expr.Literal(Value.ofBoolean(false)));
                return negated ? new Expr.Unary("NOT", eq) : eq;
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
        if (match(TokenType.MINUS)) {
            return new Expr.Unary("-", parseUnary());
        }
        if (match(TokenType.PLUS)) {
            return parseUnary();
        }
        return parsePrimary();
    }

    private Expr parsePrimary() {
        Token t = peek();

        if (t.type() == TokenType.NUMBER) {
            advance();
            String txt = t.text();
            if (txt.contains(".") || txt.contains("e") || txt.contains("E")) {
                return new Expr.Literal(Value.ofDecimal(new BigDecimal(txt)));
            }
            long lv = Long.parseLong(txt);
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
            int idx = Integer.parseInt(t.text().substring(1));
            return new Expr.Parameter(idx);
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
            return new Expr.CastExpr(inner, target.type);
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

    private String parseObjectName() {
        String first = expectIdentifier();
        if (match(TokenType.DOT)) {
            return expectIdentifier();
        }
        return first;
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

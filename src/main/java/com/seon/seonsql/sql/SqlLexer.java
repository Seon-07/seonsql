package com.seon.seonsql.sql;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.List;

public final class SqlLexer {
    private final String sql;
    private final int length;
    private int pos;
    private boolean hasRowId;

    public SqlLexer(String sql) {
        this.sql = sql;
        this.length = sql.length();
        this.pos = 0;
    }

    public List<Token> tokenize() {
        List<Token> tokens = new ArrayList<>();
        while (pos < length) {
            skipWhitespaceAndComments();
            if (pos >= length) {
                break;
            }
            int start = pos;
            char c = sql.charAt(pos);
            if (c == '\'') {
                tokens.add(readStringLiteral(start));
            } else if (c == '"' || c == '`') {
                tokens.add(readQuotedIdentifier(start, c));
            } else if (Character.isDigit(c) || (c == '.' && startsFraction(tokens))) {
                tokens.add(readNumber(start));
            } else if (Character.isLetter(c) || c == '_') {
                Token identifier = readIdentifier(start);
                tokens.add(identifier);
                hasRowId |= c == '_' && identifier.isKeyword("_rowid_");
            } else if (c == '?') {
                pos++;
                tokens.add(new Token(TokenType.PARAM, "?", start, false));
            } else if (c == '$' && pos + 1 < length && Character.isDigit(sql.charAt(pos + 1))) {
                pos++;
                int numStart = pos;
                while (pos < length && Character.isDigit(sql.charAt(pos))) {
                    pos++;
                }
                tokens.add(new Token(TokenType.PARAM, "$" + sql.substring(numStart, pos), start, false));
            } else {
                tokens.add(readSymbol(start, c));
            }
        }
        tokens.add(new Token(TokenType.EOF, "", pos, false));
        return tokens;
    }

    /** @return true when a token that was read is the name _rowid_ */
    boolean hasRowId() {
        return hasRowId;
    }

    /** '.5' is a number unless the dot is glued to an operand ("t.5", "(x).5" stay qualified references). */
    private boolean startsFraction(List<Token> tokens) {
        if (pos + 1 >= length || !Character.isDigit(sql.charAt(pos + 1))) {
            return false;
        }
        if (tokens.isEmpty() || pos == 0) {
            return true;
        }
        // keywords are IDENTIFIER tokens too, so look at the adjacent character instead of the token type
        char prev = sql.charAt(pos - 1);
        return !(Character.isLetterOrDigit(prev) || prev == '_' || prev == '$' || prev == ')' || prev == '"' || prev == '`');
    }

    private void skipWhitespaceAndComments() {
        while (pos < length) {
            char c = sql.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
            } else if (c == '-' && pos + 1 < length && sql.charAt(pos + 1) == '-') {
                pos += 2;
                while (pos < length && sql.charAt(pos) != '\n') {
                    pos++;
                }
            } else if (c == '/' && pos + 1 < length && sql.charAt(pos + 1) == '*') {
                pos += 2;
                while (pos + 1 < length && !(sql.charAt(pos) == '*' && sql.charAt(pos + 1) == '/')) {
                    pos++;
                }
                if (pos + 1 < length) {
                    pos += 2;
                } else {
                    pos = length;
                }
            } else {
                break;
            }
        }
    }

    private Token readStringLiteral(int start) {
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < length) {
            char c = sql.charAt(pos);
            if (c == '\'') {
                if (pos + 1 < length && sql.charAt(pos + 1) == '\'') {
                    sb.append('\'');
                    pos += 2;
                } else {
                    pos++;
                    return new Token(TokenType.STRING, sb.toString(), start, false);
                }
            } else {
                sb.append(c);
                pos++;
            }
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unterminated string literal at position " + start);
    }

    private Token readQuotedIdentifier(int start, char quote) {
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < length) {
            char c = sql.charAt(pos);
            if (c == quote) {
                if (pos + 1 < length && sql.charAt(pos + 1) == quote) {
                    sb.append(quote);
                    pos += 2;
                } else {
                    pos++;
                    return new Token(TokenType.IDENTIFIER, sb.toString(), start, true);
                }
            } else {
                sb.append(c);
                pos++;
            }
        }
        throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unterminated quoted identifier at position " + start);
    }

    private Token readNumber(int start) {
        while (pos < length && Character.isDigit(sql.charAt(pos))) {
            pos++;
        }
        if (pos < length && sql.charAt(pos) == '.' && pos + 1 < length && Character.isDigit(sql.charAt(pos + 1))) {
            pos++;
            while (pos < length && Character.isDigit(sql.charAt(pos))) {
                pos++;
            }
        }
        if (pos < length && (sql.charAt(pos) == 'e' || sql.charAt(pos) == 'E')) {
            int save = pos;
            pos++;
            if (pos < length && (sql.charAt(pos) == '+' || sql.charAt(pos) == '-')) {
                pos++;
            }
            if (pos < length && Character.isDigit(sql.charAt(pos))) {
                while (pos < length && Character.isDigit(sql.charAt(pos))) {
                    pos++;
                }
            } else {
                pos = save;
            }
        }
        return new Token(TokenType.NUMBER, sql.substring(start, pos), start, false);
    }

    private Token readIdentifier(int start) {
        while (pos < length) {
            char c = sql.charAt(pos);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                pos++;
            } else {
                break;
            }
        }
        return new Token(TokenType.IDENTIFIER, sql.substring(start, pos), start, false);
    }

    private Token readSymbol(int start, char c) {
        pos++;
        return switch (c) {
            case '(' -> new Token(TokenType.LPAREN, "(", start, false);
            case ')' -> new Token(TokenType.RPAREN, ")", start, false);
            case ',' -> new Token(TokenType.COMMA, ",", start, false);
            case '.' -> new Token(TokenType.DOT, ".", start, false);
            case ';' -> new Token(TokenType.SEMICOLON, ";", start, false);
            case '*' -> new Token(TokenType.STAR, "*", start, false);
            case '+' -> new Token(TokenType.PLUS, "+", start, false);
            case '-' -> new Token(TokenType.MINUS, "-", start, false);
            case '/' -> new Token(TokenType.SLASH, "/", start, false);
            case '%' -> new Token(TokenType.PERCENT, "%", start, false);
            case '=' -> new Token(TokenType.EQ, "=", start, false);
            case '!' -> {
                if (pos < length && sql.charAt(pos) == '=') {
                    pos++;
                    yield new Token(TokenType.NEQ, "!=", start, false);
                }
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected character '!' at position " + start);
            }
            case '<' -> {
                if (pos < length && sql.charAt(pos) == '=') {
                    pos++;
                    yield new Token(TokenType.LTE, "<=", start, false);
                }
                if (pos < length && sql.charAt(pos) == '>') {
                    pos++;
                    yield new Token(TokenType.NEQ, "<>", start, false);
                }
                yield new Token(TokenType.LT, "<", start, false);
            }
            case '>' -> {
                if (pos < length && sql.charAt(pos) == '=') {
                    pos++;
                    yield new Token(TokenType.GTE, ">=", start, false);
                }
                yield new Token(TokenType.GT, ">", start, false);
            }
            case '|' -> {
                if (pos < length && sql.charAt(pos) == '|') {
                    pos++;
                    yield new Token(TokenType.CONCAT, "||", start, false);
                }
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected character '|' at position " + start);
            }
            default -> throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Unexpected character '" + c + "' at position " + start);
        };
    }
}

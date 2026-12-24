package com.seon.seonsql.sql;

public record Token(TokenType type, String text, int position, boolean quoted) {
    public boolean isKeyword(String kw) {
        return type == TokenType.IDENTIFIER && !quoted && text.equalsIgnoreCase(kw);
    }
}

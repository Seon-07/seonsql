package com.seon.seonsql.catalog;

/** CHECK constraint kept as SQL text; the engine parses it on first use. */
public record CheckConstraint(String name, String sqlText) {
}

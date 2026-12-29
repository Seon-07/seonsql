package com.seon.seonsql.net;

import com.seon.seonsql.engine.CatalogQueries;
import com.seon.seonsql.engine.SqlSession;
import com.seon.seonsql.type.DataType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WireFormatTest {
    @Test
    @DisplayName("Numbers sent by older clients keep their meaning: enum order and type codes only grow at the end")
    void numbersAreFixed() {
        // when
        List<String> expects = Arrays.stream(SqlSession.Expect.values()).map(Enum::name).toList();
        List<String> kinds = Arrays.stream(CatalogQueries.Kind.values()).map(Enum::name).toList();
        List<String> types = Arrays.stream(DataType.values()).map(type -> type.getCode() + " " + type.name()).toList();

        // then
        assertEquals(List.of("ANY", "QUERY", "UPDATE"), expects);
        assertEquals(List.of("TABLES", "COLUMNS", "PRIMARY_KEYS", "INDEX_INFO", "IMPORTED_KEYS", "EXPORTED_KEYS",
                "CROSS_REFERENCE", "BEST_ROW_IDENTIFIER"), kinds);
        assertEquals(List.of("1 INT", "2 BIGINT", "3 DOUBLE", "4 DECIMAL", "5 BOOLEAN", "6 VARCHAR", "7 TIMESTAMP", "8 DATE",
                        "9 TIME", "10 BINARY"),
                types);
    }
}

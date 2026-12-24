package com.seon.seonsql.engine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BufferPoolSizeTest {
    private static final long MB = 1024 * 1024;
    private static final int PAGES_PER_MB = 256;

    @ParameterizedTest(name = "cacheMb={0}, heap {1} MB -> {2} MB")
    @CsvSource({
            // default: 64 MB, at most an eighth of the heap
            ", 4096, 64", ", 512, 64", ", 256, 32", ", 8, 1", ", 2, 1",
            // set: taken as it is, whatever the default would be
            "1, 4096, 1", "200, 4096, 200", "200, 256, 200",
            // not usable: the smallest size, or what the heap could hold
            "0, 4096, 1", "-1, 4096, 1", "-9223372036854775808, 4096, 1", "-8796093022209, 4096, 1",
            "5000, 4096, 4096", "9223372036854775807, 4096, 4096"
    })
    @DisplayName("The cache size follows the heap unless seonsql.cacheMb sets it, and is always usable")
    void cacheSize(Long cacheMb, long heapMb, int expectedMb) {
        // when
        int pages = SeonDatabase.bufferPoolSize(cacheMb, heapMb * MB);

        // then
        assertEquals(expectedMb * PAGES_PER_MB, pages);
    }
}

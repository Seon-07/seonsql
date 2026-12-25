package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.storage.MemoryDiskManager;
import com.seon.seonsql.storage.PageTemplate;
import com.seon.seonsql.storage.SlottedPage;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveredPagesTest {
    private static final List<ColumnDefinition> COLUMNS = List.of(RandomRows.column(DataType.INT, 0), RandomRows.column(DataType.VARCHAR, 0));
    private static final PageTemplate TEMPLATE = PageTemplate.create(row(1), COLUMNS, PageTemplate.EMPTY, List.of());

    private final MemoryDiskManager disk = new MemoryDiskManager();
    private final RecoveredPages pages = new RecoveredPages(disk);

    @Test
    @DisplayName("Rows of the image stay byte for byte, rows of the log are packed with the template of the page")
    void rowsOfImageAndLog() {
        // given
        byte[] image = new byte[DiskManager.PAGE_SIZE];
        SlottedPage old = SlottedPage.init(image, TEMPLATE);
        old.insertInline(TEMPLATE.toPage(row(1)));
        old.insertInline(TEMPLATE.toPage(row(2)));
        old.insertInline(row(3));
        int pageId = disk.allocatePage();
        disk.writePage(pageId, image);

        // when
        pages.putRow(pageId, 1, row(20));
        pages.putRow(pageId, 5, row(50));
        pages.buildAll(id -> true);
        pages.writeAll();

        // then
        SlottedPage page = new SlottedPage(disk.readPage(pageId));
        assertArrayEquals(TEMPLATE.bytes(), page.readTemplate().bytes());
        assertArrayEquals(TEMPLATE.toPage(row(1)), page.readInline(0));
        assertArrayEquals(TEMPLATE.toPage(row(20)), page.readInline(1));
        assertArrayEquals(row(3), page.readInline(2));
        assertFalse(page.isSlotAlive(3) || page.isSlotAlive(4));
        assertArrayEquals(TEMPLATE.toPage(row(50)), page.readInline(5));
        assertTrue(TEMPLATE.toPage(row(50)).length < row(50).length, "precondition: the template makes rows shorter");
    }

    @Test
    @DisplayName("A page that never reached the disk gets the template of its first log record, none for an empty one")
    void missingPageGetsTemplateOfLog() {
        // when
        pages.initPage(0, TEMPLATE.bytes());
        pages.initPage(1, new byte[0]);
        pages.putRow(0, 0, row(7));
        pages.putRow(1, 0, row(7));
        pages.buildAll(id -> true);
        pages.writeAll();

        // then
        SlottedPage packed = new SlottedPage(disk.readPage(0));
        SlottedPage plain = new SlottedPage(disk.readPage(1));
        assertArrayEquals(TEMPLATE.bytes(), packed.readTemplate().bytes());
        assertArrayEquals(TEMPLATE.toPage(row(7)), packed.readInline(0));
        assertEquals(0, plain.readTemplate().bytes().length);
        assertArrayEquals(row(7), plain.readInline(0));
    }

    @Test
    @DisplayName("A page the log starts has the template and the rows of the log only, whatever is on the disk")
    void pageOfLogReplacesDisk() {
        // given
        byte[] image = new byte[DiskManager.PAGE_SIZE];
        SlottedPage.init(image, PageTemplate.EMPTY).insertInline(row(1));
        int pageId = disk.allocatePage();
        disk.writePage(pageId, image);

        // when
        pages.initPage(pageId, TEMPLATE.bytes());
        pages.putRow(pageId, 1, row(2));
        pages.buildAll(id -> true);
        pages.writeAll();

        // then
        SlottedPage page = new SlottedPage(disk.readPage(pageId));
        assertArrayEquals(TEMPLATE.bytes(), page.readTemplate().bytes());
        assertFalse(page.isSlotAlive(0));
        assertArrayEquals(TEMPLATE.toPage(row(2)), page.readInline(1));
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, SlottedPage.MAX_SLOTS, 1 << 20, Integer.MAX_VALUE})
    @DisplayName("A slot number no page can have is refused at once, but does not matter on a page of no table")
    void damagedSlotNumber(int slotId) {
        // given
        pages.initPage(0, TEMPLATE.bytes());
        pages.putRow(0, slotId, row(1));

        // when
        SeonSqlException e = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> assertThrows(SeonSqlException.class, () -> pages.buildAll(id -> true)));
        pages.buildAll(id -> false);
        pages.writeAll();

        // then
        assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
        assertTrue(e.getMessage().contains("page 0 ") && e.getMessage().contains("slot " + slotId), e.getMessage());
        assertEquals(0, disk.getTotalPageCount());
    }

    private static byte[] row(int id) {
        return RowCodec.encode(new Value[] {Value.ofInt(id), Value.ofVarchar("ORD-2026-" + id)}, COLUMNS);
    }
}

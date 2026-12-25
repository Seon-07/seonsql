package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MatchReaderTest {
    private static final int ROWS = 400;

    private final SeonDatabase db = new SeonDatabase("match-reader", null, 2000);
    private Transaction tx;
    private TableMetadata meta;

    @BeforeEach
    void setUp() {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, v VARCHAR(9000))");
        for (int id = 0; id < ROWS; id++) {
            autocommit(db, "INSERT INTO t VALUES (" + id + ", " + id % 3 + ", '" + (id % 50 == 1 ? "long".repeat(1500) : "v") + id + "')");
        }
        meta = db.getCatalog().getTable("t");
        tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
    }

    @AfterEach
    void tearDown() {
        db.rollback(tx);
        db.close();
    }

    private MatchReader reader(String where, int... columns) {
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("t", null, meta.getColumns());
        BitSet wanted = new BitSet();
        for (int column : columns) {
            wanted.set(column);
        }
        return new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, SqlParser.parseStandaloneExpression(where),
                new ExprEvaluator(null, null, List.of()), wanted);
    }

    @Test
    @DisplayName("Rows and values kept from one match do not change when the reader goes on to other rows and pages")
    void matchesMayBeKept() {
        MatchReader matches = reader("n = 1 AND v LIKE '%1%'", 0, 2);
        List<RowContext> rows = new ArrayList<>();
        List<Value[]> values = new ArrayList<>();
        List<RecordId> rids = new ArrayList<>();
        for (int pageId : meta.getPageIds()) {
            matches.loadPage(pageId);
            while (matches.next()) {
                rows.add(matches.row());
                values.add(matches.values());
                rids.add(matches.rid());
            }
        }

        List<Integer> expected = new ArrayList<>();
        for (int id = 1; id < ROWS; id += 3) {
            if (("" + id).contains("1")) {
                expected.add(id);
            }
        }
        assertEquals(expected, rows.stream().map(row -> row.getAt(0).asInt()).toList());
        for (int i = 0; i < rows.size(); i++) {
            int id = expected.get(i);
            assertEquals((id % 50 == 1 ? "long".repeat(1500) : "v") + id, rows.get(i).getAt(2).asString());
            assertArrayEquals(rows.get(i).getValues(), values.get(i));
            assertNull(values.get(i)[1], "a column that only WHERE reads");
        }

        // one at a time, as rows found by an index are read
        MatchReader alone = reader("n = 1", 2);
        for (int i = 0; i < rids.size(); i++) {
            assertEquals(1, alone.loadRows(List.of(rids.get(i)), 0));
            assertEquals(true, alone.next());
            assertEquals(rows.get(i).getAt(2), alone.row().getAt(2));
            assertEquals(rids.get(i), alone.rid());
            assertEquals(false, alone.next());
        }
    }

    @Test
    @DisplayName("A column that was left out is an error, not NULL")
    void unreadColumn() {
        MatchReader matches = reader("n = 1", 0, 7);
        matches.loadPage(meta.getPageIds().get(0));
        matches.next();
        RowContext row = matches.row();

        assertEquals(1, row.getAt(0).asInt());
        assertThrows(IllegalStateException.class, () -> row.getAt(1));
        assertThrows(IllegalStateException.class, () -> row.get(null, "v"));
    }

    @Test
    @DisplayName("Matches of which no column is wanted are one object")
    void countingMakesNoRows() {
        MatchReader matches = reader("n = 1");
        matches.loadPage(meta.getPageIds().get(0));
        matches.next();
        RowContext first = matches.row();
        matches.next();

        assertSame(first, matches.row());
    }
}

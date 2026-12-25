package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.storage.BufferPoolManager;
import com.seon.seonsql.storage.MemoryDiskManager;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowKeyReaderTest {
    @Test
    @DisplayName("Reads and compares keys like whole rows, in packed, long and short rows and with keys of other types or lengths")
    void comparesLikeWholeRows() {
        Random random = new Random(27);
        int equal = 0;
        int longRows = 0;
        for (int round = 0; round < 300; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.named(RandomRows.columns(random, 3 + random.nextInt(10)));
            TableMetadata meta = table(columns.subList(0, columns.size() - 2));
            BufferPoolManager pool = new BufferPoolManager(new MemoryDiskManager(), 64);
            TableHeap heap = new TableHeap(pool, meta);
            Value[] base = RandomRows.row(random, columns);
            List<RecordId> rids = new ArrayList<>();
            List<byte[]> rows = new ArrayList<>();
            for (int i = 0; i < 150; i++) {
                if (i == 50 || i == 100) {
                    meta.addColumn(columns.get(meta.getColumns().size()));
                }
                Value[] row = Arrays.copyOf(RandomRows.row(random, columns), meta.getColumns().size());
                for (int c = 0; c < row.length; c++) {
                    row[c] = random.nextInt(3) > 0 ? base[c] : row[c];
                    if (random.nextInt(60) == 0 && columns.get(c).getType() == DataType.VARCHAR) {
                        row[c] = Value.ofVarchar(RandomRows.text(i, 3_000 + random.nextInt(9_000)));
                    }
                }
                rows.add(RowCodec.encode(row, meta.getColumns()));
                rids.add(heap.insert(rows.get(i)));
                longRows += rows.get(i).length > 4_100 ? 1 : 0;
            }

            for (int i = 0; i < 400; i++) {
                int[] positions = random.ints(0, columns.size()).distinct().limit(1 + random.nextInt(3)).toArray();
                RowKeyReader reader = new RowKeyReader(heap, pool, positions);
                int at = random.nextInt(rows.size());
                Value[] key = key(rows.get(at), columns, positions);
                Value[] other = key(rows.get(random.nextInt(3) == 0 ? random.nextInt(rows.size()) : at), columns, positions);
                other = Arrays.copyOf(other, 1 + random.nextInt(other.length));
                int changed = random.nextInt(other.length);
                other[changed] = random.nextInt(9) == 0 ? Value.NULL
                        : random.nextBoolean() ? RandomRows.near(random, other[changed]) : other[changed];

                // when
                int cmp = reader.compare(rids.get(at), new IndexKey(other));

                // then
                assertArrayEquals(key, reader.read(rids.get(at)).getValues());
                int expected = new IndexKey(Arrays.copyOf(key, other.length)).compareTo(new IndexKey(other));
                assertEquals(Integer.signum(expected), Integer.signum(cmp),
                        "round " + round + ": " + Arrays.toString(key) + " against " + Arrays.toString(other));
                equal += cmp == 0 ? 1 : 0;
            }
        }
        assertTrue(equal > 10_000 && longRows > 500, "precondition: " + equal + " equal keys, " + longRows + " long rows");
    }

    @Test
    @DisplayName("A column that took the place of a dropped one is read as its own type")
    void replacedColumn() {
        // given
        List<ColumnDefinition> columns = RandomRows.named(List.of(RandomRows.column(DataType.INT, 0),
                RandomRows.column(DataType.VARCHAR, 0), RandomRows.column(DataType.BIGINT, 0)));
        TableMetadata meta = table(columns.subList(0, 2));
        BufferPoolManager pool = new BufferPoolManager(new MemoryDiskManager(), 16);
        TableHeap heap = new TableHeap(pool, meta);
        RowKeyReader reader = new RowKeyReader(heap, pool, new int[] {1});
        RecordId rid = heap.insert(RowCodec.encode(new Value[] {Value.ofInt(1), Value.ofVarchar("a")}, meta.getColumns()));
        assertEquals(0, reader.compare(rid, new IndexKey(Value.ofVarchar("a"))));

        // when
        meta.dropColumn("c1");
        meta.addColumn(columns.get(2));
        rid = heap.update(rid, RowCodec.encode(new Value[] {Value.ofInt(1), Value.ofBigInt(5)}, meta.getColumns()));

        // then
        assertEquals(new IndexKey(Value.ofBigInt(5)), reader.read(rid));
        assertTrue(reader.compare(rid, new IndexKey(Value.ofBigInt(6))) < 0);
    }

    private static TableMetadata table(List<ColumnDefinition> columns) {
        return new TableMetadata("t", columns, List.of(), List.of(), List.of(), List.of(), 1);
    }

    private static Value[] key(byte[] row, List<ColumnDefinition> columns, int[] positions) {
        Value[] values = RowCodec.decode(row, columns);
        return Arrays.stream(positions).mapToObj(position -> values[position]).toArray(Value[]::new);
    }
}

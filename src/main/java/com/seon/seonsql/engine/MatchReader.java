package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.storage.PageBounds;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;

import java.util.BitSet;
import java.util.List;

/** Goes through the rows of a table that WHERE holds for, one at a time; for one thread. */
final class MatchReader {
    /** Fewer pages are read before their bounds could help. */
    private static final int MIN_PAGES = 8;

    private final VisibleRows rows;
    private final TableMetadata meta;
    private final RowContext.SchemaLayout layout;
    private final Expr where;
    private final ExprEvaluator evaluator;
    private final BitSet columns;
    private final boolean hasRowId;
    /** Made for the first row, since it reads columns of enclosing queries; null before. */
    private FastFilter filter;
    /** Columns of a match that the filter has not read. */
    private int[] unread;
    /** Columns of a match that the filter has read. */
    private int[] known;
    private boolean isPageSkipped;
    /** The page that is measured, or -1, and the ticket for its box. */
    private int measuredPageId = -1;
    private long ticket;
    /** Every match when no column of it is wanted. */
    private RowContext blank;

    /**
     * @param layout of this table only, which where is evaluated against
     * @param where as it was written, null for every row
     * @param columns that values and row have besides _rowid_, null for all; the others are errors there
     */
    MatchReader(VisibleRows rows, TableMetadata meta, RowContext.SchemaLayout layout, Expr where, ExprEvaluator evaluator,
                BitSet columns) {
        this.rows = rows;
        this.meta = meta;
        this.layout = layout;
        this.where = where;
        this.evaluator = evaluator;
        this.columns = columns;
        this.hasRowId = layout.endsWithRowId();
    }

    /** Goes before the first match of a page, which is not read when the filter knows that it has none. */
    void loadPage(int pageId) {
        measuredPageId = -1;
        isPageSkipped = filter != null && filter.isExcluded(pageId);
        if (isPageSkipped) {
            return;
        }
        PageBounds.Column measured = filter == null ? null : filter.measured();
        measuredPageId = measured == null ? -1 : pageId;
        ticket = rows.loadPage(pageId, measured);
    }

    /** @return the position of the first rid that is not loaded, to be given as the next from */
    int loadRows(List<RecordId> rids, int from) {
        isPageSkipped = false;
        measuredPageId = -1;
        return rows.loadRows(rids, from);
    }

    /**
     * @return false after the last match of what was loaded
     * @implNote what does not run for every row is kept out, or the method gets too long to be compiled into its callers
     */
    boolean next() {
        while (!isPageSkipped && rows.next()) {
            if (filter == null) {
                openFilter();
            }
            if (filter.matches(rows.row())) {
                return true;
            }
        }
        if (measuredPageId >= 0) {
            finishMeasuring();
        }
        return false;
    }

    private void openFilter() {
        filter = new FastFilter(new ColumnBinder(layout, evaluator).bind(where), meta.getColumns(), layout, evaluator);
        filter.readRowIdsFrom(rows);
        int pageCount = where == null ? 0 : meta.pageCount();
        if (pageCount >= MIN_PAGES) {
            filter.useBounds(rows.bounds(), pageCount);
        }
        int width = meta.getColumns().size();
        BitSet unknown = columns == null ? new BitSet(width) : columns.get(0, width);
        if (columns == null) {
            unknown.set(0, width);
        }
        BitSet both = (BitSet) filter.columnsRead().clone();
        both.and(unknown);
        known = FastFilter.slots(both);
        unknown.andNot(both);
        unread = FastFilter.slots(unknown);
    }

    private void finishMeasuring() {
        while (rows.nextInPage()) {
            filter.measure(rows.row());
        }
        if (rows.hasLongRow()) {
            filter.measure(null);
        }
        filter.fillBox(measuredPageId, ticket);
        measuredPageId = -1;
    }

    BitSet columns() {
        return columns;
    }

    RecordId rid() {
        return rows.rid();
    }

    /** Same as to.add of a column of the current match. */
    void addTo(Accumulator to, int column) {
        RowReader row = rows.row();
        if (row.isNull(column)) {
            return;
        }
        ColumnDefinition definition = meta.getColumns().get(column);
        switch (definition.getType()) {
            case INT -> to.addInt((int) row.longValue(column));
            case BIGINT -> to.addLong(row.longValue(column));
            case DOUBLE -> to.addDouble(row.doubleValue(column));
            case DECIMAL -> {
                if (row.isLong(column)) {
                    to.addDecimal(row.longValue(column), definition.getScale());
                } else {
                    to.add(row.value(column));
                }
            }
            default -> to.add(row.value(column));
        }
    }

    Value value(int column) {
        return rows.row().value(column);
    }

    /** @return an array the caller may keep but not change */
    Value[] values() {
        int width = meta.getColumns().size();
        if (unread.length == width && !hasRowId) {
            return rows.row().values();
        }
        Value[] values = new Value[hasRowId ? width + 1 : width];
        if (hasRowId) {
            values[width] = Value.ofBigInt(rid().asLong());
        }
        for (int column : known) {
            values[column] = filter.valueOf(column);
        }
        rows.row().values(unread, values, 0);
        return values;
    }

    /** @return the current match, which stays as it is when the reader goes on */
    RowContext row() {
        if (known.length + unread.length > 0 || hasRowId) {
            return new RowContext(layout, values(), evaluator.scope());
        }
        if (blank == null) {
            blank = new RowContext(layout, values(), evaluator.scope());
        }
        return blank;
    }
}

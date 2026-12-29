package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.index.BPlusTree;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.type.DataType;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Inspects how SeonSQL plans a SQL statement without adding any overhead to normal query execution.
 * Mirrors {@link QueryExecutor}'s {@link IndexPlanner}, {@link FastFilter}, {@link ColumnBinder}, and {@link Aggregation} paths.
 */
public final class QueryExplainer {
    private QueryExplainer() {
    }

    public static Map<String, Object> explain(SeonDatabase db, String sql, boolean analyze) {
        Statement parsed = SqlParser.parse(sql);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sql", sql);
        out.put("statementType", parsed.getClass().getSimpleName().replace("Stmt", "").toUpperCase(Locale.ROOT));

        List<Map<String, Object>> steps = new ArrayList<>();
        List<String> hints = new ArrayList<>();

        if (parsed instanceof Statement.SelectStmt select) {
            explainSelect(db, select, out, steps, hints);
        } else if (parsed instanceof Statement.UpdateStmt upd) {
            explainMutation(db, new Statement.TableRef(upd.tableName(), upd.alias(), upd.hasRowId()), upd.where(), "UPDATE", out, steps, hints);
        } else if (parsed instanceof Statement.DeleteStmt del) {
            explainMutation(db, new Statement.TableRef(del.tableName(), del.alias(), del.hasRowId()), del.where(), "DELETE", out, steps, hints);
        } else if (parsed instanceof Statement.InsertStmt ins) {
            out.put("accessType", "TABLE_INSERT");
            out.put("targetTable", ins.tableName());
            steps.add(step("INSERT", "Table Insert -> " + ins.tableName(), "OK",
                    "FreeSpaceHints 기반 O(1) 슬롯 탐색 후 행 저장 및 인덱스 갱신"));
            if (ins.source() != null) {
                explainSelect(db, ins.source(), new LinkedHashMap<>(), steps, hints);
            }
        } else if (parsed instanceof Statement.MergeStmt merge) {
            out.put("accessType", "TABLE_MERGE");
            out.put("targetTable", merge.tableName());
            steps.add(step("MERGE", "Table Merge -> " + merge.tableName(), "INFO",
                    "원본 행을 모두 읽고 ON 조건의 인덱스나 _rowid_ 로 대상 행을 찾아 WHEN 절 적용"));
        } else {
            out.put("accessType", "UTILITY");
            steps.add(step("COMMAND", out.get("statementType").toString(), "INFO", "DDL 또는 세션 명령"));
        }

        out.put("steps", steps);
        out.put("hints", hints);

        if (analyze) {
            out.put("analyze", runAnalyze(db, sql, parsed instanceof Statement.SelectStmt));
        }
        return out;
    }

    private static void explainSelect(
            SeonDatabase db,
            Statement.SelectStmt stmt,
            Map<String, Object> out,
            List<Map<String, Object>> steps,
            List<String> hints
    ) {
        if (stmt.hasWindow()) {
            WindowSelect plan = new WindowSelect(stmt, new ExprEvaluator(new QueryExecutor(db), null, List.of(), null,
                    new ExprEvaluator.StatementCache()));
            explainSelect(db, plan.inner(), out, steps, hints);
            steps.add(step("WINDOW", "Window Functions (" + plan.calls().size() + ")", "INFO",
                    "조건에 맞는 행을 모두 읽은 뒤 PARTITION BY 로 나누고 ORDER BY 로 정렬해 계산. 창이 같은 함수는 한 번만 정렬"));
            explainResult(stmt, false, false, steps);
            return;
        }
        if (stmt.from() == null) {
            out.put("accessType", "EXPRESSION_ONLY");
            steps.add(step("EVAL", "Constant Expression Evaluation", "OK", "테이블 스캔 없음"));
            return;
        }
        if (stmt.hasDerivedTable()) {
            explainDerivedSelect(db, stmt, out, steps, hints);
            return;
        }
        String tableName = stmt.from().tableName();
        out.put("targetTable", tableName);
        if (!db.getCatalog().hasTable(tableName)) {
            if ("sequences".equalsIgnoreCase(tableName)) {
                out.put("accessType", "VIRTUAL_CATALOG");
                steps.add(step("VIRTUAL", "Virtual Table: sequences", "INFO", "카탈로그 시퀀스 메타데이터 조회"));
                return;
            }
            throw new IllegalArgumentException("Table not found: " + tableName);
        }

        TableMetadata baseMeta = db.getCatalog().getTable(tableName);
        out.put("tablePages", baseMeta.pageCount());
        out.put("totalColumns", baseMeta.getColumns().size());

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(baseMeta, stmt.from().alias(), stmt.from().hasRowId());
        RowContext.SchemaLayout joined = layout;
        int[] ends = new int[stmt.joins().size() + 1];
        if (!stmt.joins().isEmpty()) {
            joined = new RowContext.SchemaLayout();
            joined.addTable(baseMeta, stmt.from().alias(), stmt.from().hasRowId());
            for (int i = 0; i < stmt.joins().size(); i++) {
                Statement.TableRef right = stmt.joins().get(i).table();
                ends[i] = joined.size();
                joined.addTable(db.getCatalog().getTable(right.tableName()), right.alias(), right.hasRowId());
            }
            ends[stmt.joins().size()] = joined.size();
        }

        BitSet colsRead = ColumnBinder.columnsRead(stmt.joins().isEmpty() ? stmt.withoutWhere() : stmt, joined);
        int readColCount = colsRead == null ? baseMeta.getColumns().size() : colsRead.cardinality();
        out.put("columnsRead", readColCount);
        out.put("partialColumnDecode", colsRead != null && readColCount < baseMeta.getColumns().size());

        boolean hasAggregate = !stmt.groupBy().isEmpty()
                || stmt.having() != null
                || stmt.items().stream().anyMatch(it -> !it.allColumns() && ExprEvaluator.containsAggregate(it.expr()));
        boolean hasLimit = stmt.limit() != null;
        boolean hasOrderBy = !stmt.orderBy().isEmpty();

        QueryExecutor executor = new QueryExecutor(db);
        ExprEvaluator evaluator = new ExprEvaluator(executor, null, List.of(), null, new ExprEvaluator.StatementCache());
        IndexPlanner planner = new IndexPlanner(db);

        // 1. Check Index-Only Aggregate (COUNT(*), MIN, MAX with no WHERE / JOIN / GROUP BY)
        if (stmt.joins().isEmpty() && stmt.where() == null && stmt.groupBy().isEmpty()
                && stmt.having() == null && !stmt.distinct() && !hasOrderBy && !stmt.forUpdate()
                && isIndexOnlyAggregateCandidate(db, baseMeta, stmt)) {
            out.put("accessType", "INDEX_ONLY_AGGREGATE");
            steps.add(step("INDEX_ONLY", "Index Metadata / Extreme Lookup on " + baseMeta.getTableName(), "FAST",
                    "행 데이터를 읽지 않고 인메모리 B+Tree 인덱스 메타/양끝단에서 즉시 계산 (O(1) ~ O(log N))"));
            return;
        }

        boolean isSplit = !stmt.joins().isEmpty() && QueryExecutor.isIndexUsable(stmt);
        Expr[] whereByStep = isSplit ? QueryExecutor.splitWhereByJoin(stmt.where(), joined, ends, evaluator) : null;
        Expr where = isSplit ? whereByStep[0] : stmt.where();
        ImpliedConditions implied = isSplit ? new ImpliedConditions(stmt, whereByStep, joined, ends, evaluator) : null;
        IndexPlanner.Conditions conditions = new IndexPlanner.Conditions(baseMeta, layout, where,
                implied == null ? null : () -> implied.on(0), evaluator);

        // 2. Check ORDER BY + LIMIT Index-Ordered Early-Stop
        IndexPlanner.SortedScan sortedScan = null;
        if (stmt.joins().isEmpty() && !stmt.forUpdate() && !hasAggregate && hasOrderBy && hasLimit) {
            List<IndexPlanner.SortKey> sortKeys = extractSortKeys(stmt, baseMeta);
            if (sortKeys != null && !sortKeys.isEmpty()) {
                List<IndexPlanner.SortKey> openKeys = sortKeys.stream()
                        .filter(k -> conditions.of(k.columnName()).equal() == null).toList();
                if (!openKeys.isEmpty()) {
                    sortedScan = planner.planSorted(conditions, openKeys);
                }
            }
        }

        if (sortedScan != null && sortedScan.isReadable()) {
            IndexDefinition matchedDef = findIndexByTree(db, baseMeta, sortedScan.tree());
            String idxName = matchedDef != null ? matchedDef.getName() : "index";
            String idxCols = matchedDef != null ? String.join(", ", matchedDef.getColumns()) : "";
            String dir = sortedScan.isDescending() ? "DESC (역방향)" : "ASC (정방향)";

            out.put("accessType", "INDEX_ORDERED_LIMIT");
            out.put("indexName", idxName);
            out.put("indexColumns", matchedDef != null ? matchedDef.getColumns() : List.of());
            out.put("scanDirection", sortedScan.isDescending() ? "DESC" : "ASC");
            steps.add(step("INDEX_ORDERED", "Index-Ordered Scan: " + idxName + " (" + idxCols + ")", "FAST",
                    "방향: " + dir + " · LIMIT 건수 충족 시 즉시 조기 중단(Early-Stop), 별도 메모리 정렬 생략"));
        } else {
            // 3. Regular WHERE Index Scan
            IndexPlanner.IndexScan indexScan = where != null || conditions.implied() != null ? planner.plan(conditions, false) : null;
            if (indexScan != null) {
                IndexDefinition matchedDef = findIndexByTree(db, baseMeta, indexScan.tree());
                String idxName = indexScan.rows() != null ? "_rowid_" : matchedDef != null ? matchedDef.getName() : "index";
                String idxCols = matchedDef != null ? String.join(", ", matchedDef.getColumns()) : "";
                int est = indexScan.countUpTo(4096);
                String estStr = est > 4096 ? "4,096+ entries" : (est + " entries");

                out.put("accessType", "INDEX_SCAN");
                out.put("indexName", idxName);
                out.put("indexColumns", matchedDef != null ? matchedDef.getColumns() : List.of());
                out.put("estimatedIndexEntries", est);
                steps.add(step("INDEX_SCAN", "B+Tree Index Scan: " + idxName + " (" + idxCols + ")", "FAST",
                        "예상 인덱스 매칭: " + estStr + " · 후보 RID만 힙에서 조회"));
            } else {
                // 4. Full Table Scan (+ FastFilter / PageBounds check)
                out.put("accessType", "FULL_TABLE_SCAN");
                boolean pageBounds = false;
                int fastTests = 0;
                if (stmt.joins().isEmpty() && stmt.where() != null) {
                    ColumnBinder binder = new ColumnBinder(layout, evaluator);
                    Expr boundWhere = binder.bind(stmt.where());
                    FastFilter ff = new FastFilter(boundWhere, baseMeta.getColumns(), layout, evaluator);
                    fastTests = ff.fastTestCount();
                    pageBounds = ff.canSkipPages();
                }
                out.put("fastFilterPredicates", fastTests);
                out.put("pageBoundsEligible", pageBounds);

                String detail = baseMeta.pageCount() + "개 4KB 페이지 스캔";
                if (pageBounds) {
                    detail += " · PageBounds(Min/Max Zone Map) 페이지 스킵 활성";
                }
                if (fastTests > 0) {
                    detail += " · FastFilter 조건 " + fastTests + "개 적용";
                }
                if (colsRead != null && readColCount < baseMeta.getColumns().size()) {
                    detail += " · 부분 디코딩(" + readColCount + "/" + baseMeta.getColumns().size() + " 컬럼)";
                }
                steps.add(step("SEQ_SCAN", "Sequential Table Scan: " + baseMeta.getTableName(),
                        pageBounds ? "INFO" : "WARN", detail));

                if (stmt.where() != null) {
                    String suggested = suggestIndex(baseMeta, stmt.where());
                    if (suggested != null) {
                        hints.add(suggested);
                    }
                } else if (hasOrderBy && hasLimit) {
                    hints.add("ORDER BY 컬럼이 선두인 인덱스를 추가하면 전체 정렬 없이 Top-K 조기 중단(Index-Ordered Scan)을 탈 수 있습니다.");
                }
            }
        }

        // 5. Partial Column Read step
        if (colsRead != null && readColCount < baseMeta.getColumns().size() && stmt.joins().isEmpty()) {
            steps.add(step("PROJECTION", "Partial Column Decode (RowReader)", "FAST",
                    "전체 " + baseMeta.getColumns().size() + "개 중 필요한 " + readColCount + "개 컬럼만 페이지에서 직접 역직렬화"));
        }

        // 6. Joins
        if (!stmt.joins().isEmpty()) {
            for (Statement.JoinClause jc : stmt.joins()) {
                TableMetadata jm = db.getCatalog().getTable(jc.table().tableName());
                steps.add(step("JOIN", jc.joinType() + " JOIN " + jm.getTableName(), "INFO",
                        "조인 대상 페이지: " + jm.pageCount() + "개 (ON 조건 인덱스 일치 시 Index Nested Loop 적용)"));
            }
        }

        if (hasAggregate) {
            out.put("streamingAggregation", stmt.joins().isEmpty());
        }
        explainResult(stmt, hasAggregate, sortedScan != null, steps);
    }

    /** Adds the steps behind WHERE: aggregation, sort and limit. */
    private static void explainResult(Statement.SelectStmt stmt, boolean hasAggregate, boolean isIndexSorted, List<Map<String, Object>> steps) {
        // 7. Aggregation
        if (hasAggregate) {
            steps.add(step("AGGREGATE", stmt.groupBy().isEmpty() ? "Streaming Accumulator" : "Streaming GROUP BY Aggregation",
                    stmt.joins().isEmpty() ? "FAST" : "INFO",
                    stmt.joins().isEmpty()
                            ? "행 전체를 힙에 모으지 않고 스캔하며 즉시 누적 집계"
                            : "조인 결과 기준 그룹 집계"));
        }

        // 8. Sort / Limit
        if (!stmt.orderBy().isEmpty() && !isIndexSorted) {
            steps.add(step("SORT", "In-Memory Sort (" + stmt.orderBy().size() + " key)", "WARN",
                    "인덱스 정렬 순서를 재사용하지 못해 결과 행을 메모리에서 정렬"));
        }
        if (stmt.limit() != null) {
            steps.add(step("LIMIT", "Limit / Offset Slice", "OK",
                    isIndexSorted ? "인덱스 스캔 단계에서 조기 종료됨" : "필요 건수만큼 결과 슬라이스"));
        }
    }

    private static void explainDerivedSelect(
            SeonDatabase db,
            Statement.SelectStmt stmt,
            Map<String, Object> out,
            List<Map<String, Object>> steps,
            List<String> hints
    ) {
        QueryExecutor executor = new QueryExecutor(db);
        ExprEvaluator evaluator = new ExprEvaluator(executor, null, List.of(), null, new ExprEvaluator.StatementCache());
        DerivedSelect plan = new DerivedSelect(stmt, executor, null, evaluator);
        List<List<DerivedTable.Condition>> conditions = plan.conditions();
        Expr[] whereByStep = plan.whereByStep();
        out.put("accessType", "DERIVED_TABLE");
        out.put("targetTable", stmt.from().tableName().isEmpty() ? "(derived)" : stmt.from().tableName());
        for (int i = 0; i <= stmt.joins().size(); i++) {
            Statement.TableRef ref = DerivedTable.FromItems.refOf(stmt, i);
            DerivedTable derived = plan.from().derived()[i];
            if (i > 0) {
                steps.add(step("JOIN", stmt.joins().get(i - 1).joinType() + " JOIN " + (derived == null ? ref.tableName() : "(derived)"),
                        "INFO", derived == null ? "ON 조건 인덱스 일치 시 Index Nested Loop 적용" : "왼쪽 행이 적으면 조인 키를 파생 테이블 안쪽 조건으로 전달"));
            }
            if (derived != null) {
                explainSource(db, derived, conditions.get(i), evaluator, steps, hints);
            } else if (i == 0) {
                explainSelect(db, new Statement.SelectStmt(false, List.of(new Statement.SelectItem(null, null, true, null)), ref, List.of(),
                        whereByStep == null ? null : whereByStep[0], List.of(), null, List.of(), null, null, false,
                        Statement.LockWait.DEFAULT), new LinkedHashMap<>(), steps, hints);
            }
        }
        explainResult(stmt, QueryExecutor.hasAggregate(stmt), false, steps);
    }

    private static void explainSource(
            SeonDatabase db,
            DerivedTable table,
            List<DerivedTable.Condition> conditions,
            ExprEvaluator evaluator,
            List<Map<String, Object>> steps,
            List<String> hints
    ) {
        switch (table.source()) {
            case null -> steps.add(step("TEMPORARY", "Global Temporary Table", "OK", "트랜잭션이 메모리에 가진 행만 읽음"));
            case Statement.SetOperation operation -> {
                steps.add(step("SET_OPERATION", operation.operator().name().replace('_', ' ') + " of " + table.inputs().size() + " queries",
                        "INFO", "안쪽으로 전달한 조건: " + conditions.size() + "개"));
                table.inputs().forEach(input -> explainSource(db, input, table.conditionsFor(input, conditions), evaluator, steps, hints));
            }
            case Statement.RowValues values ->
                    steps.add(step("VALUES", "VALUES of " + values.rows().size() + " rows", "OK", "테이블 스캔 없음"));
            case Statement.SelectStmt select -> {
                Statement.SelectStmt narrowed = table.narrowed(conditions, evaluator);
                if (narrowed == null) {
                    steps.add(step("SKIPPED", "Query without matching rows", "FAST", "전달한 조건이 항상 거짓이라 읽지 않음"));
                } else {
                    explainSelect(db, narrowed, new LinkedHashMap<>(), steps, hints);
                }
            }
        }
    }

    private static void explainMutation(
            SeonDatabase db,
            Statement.TableRef target,
            Expr where,
            String kind,
            Map<String, Object> out,
            List<Map<String, Object>> steps,
            List<String> hints
    ) {
        String tableName = target.tableName();
        out.put("targetTable", tableName);
        TableMetadata meta = db.getCatalog().getTable(tableName);
        out.put("tablePages", meta.pageCount());

        if (where == null) {
            out.put("accessType", "FULL_TABLE_SCAN");
            steps.add(step("SEQ_SCAN", "Full Table Scan -> " + kind + " " + tableName, "WARN",
                    "WHERE 조건 없음: 전체 " + meta.pageCount() + "개 페이지 스캔 후 행 락 획득"));
            hints.add("WHERE 조건 없는 " + kind + "는 테이블 전체 행을 변경합니다.");
            return;
        }
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable(meta, target.alias(), target.hasRowId());
        ExprEvaluator evaluator = new ExprEvaluator(new QueryExecutor(db), null, List.of(), null, new ExprEvaluator.StatementCache());
        IndexPlanner.Conditions conds = new IndexPlanner.Conditions(meta, layout, where, evaluator);
        IndexPlanner.IndexScan scan = new IndexPlanner(db).plan(conds, false);
        if (scan != null) {
            IndexDefinition def = findIndexByTree(db, meta, scan.tree());
            String idxName = scan.rows() != null ? "_rowid_" : def != null ? def.getName() : "index";
            out.put("accessType", "INDEX_SCAN");
            out.put("indexName", idxName);
            steps.add(step("INDEX_SCAN", "B+Tree Index Lookup: " + idxName, "FAST",
                    "대상 행만 인덱스 탐색 후 Row-Level X-Lock + MVCC 업데이트"));
        } else {
            out.put("accessType", "FULL_TABLE_SCAN");
            steps.add(step("SEQ_SCAN", "Full Table Scan -> " + kind + " " + tableName, "WARN",
                    meta.pageCount() + "개 페이지 전체 탐색 후 일치 행 수정"));
            String suggested = suggestIndex(meta, where);
            if (suggested != null) {
                hints.add(suggested);
            }
        }
    }

    private static Map<String, Object> runAnalyze(SeonDatabase db, String sql, boolean isSelect) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (!isSelect) {
            m.put("skipped", true);
            m.put("reason", "데이터 변경 문장(DML/DDL)은 안전을 위해 EXPLAIN ANALYZE 자동 실행을 생략합니다.");
            return m;
        }
        EmbeddedSession session = new EmbeddedSession(db);
        long hitsBefore = db.getIndexHitCount();
        long scansBefore = db.getFullScanCount();
        long t0 = System.nanoTime();
        try {
            QueryResult res = session.execute(sql, List.of(), SqlSession.Expect.QUERY, 5_000, new StatementLimit(15_000L));
            double ms = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 1000.0) / 1000.0;
            m.put("skipped", false);
            m.put("actualMs", ms);
            m.put("actualRows", res.getRows().size());
            m.put("indexHitsDelta", Math.max(0L, db.getIndexHitCount() - hitsBefore));
            m.put("fullScansDelta", Math.max(0L, db.getFullScanCount() - scansBefore));
        } catch (SQLException e) {
            m.put("error", e.getMessage());
        }
        return m;
    }

    private static boolean isIndexOnlyAggregateCandidate(SeonDatabase db, TableMetadata meta, Statement.SelectStmt stmt) {
        if (stmt.items().isEmpty()) {
            return false;
        }
        List<IndexDefinition> indexes = db.collectEffectiveIndexes(meta);
        if (indexes.isEmpty()) {
            return false;
        }
        for (Statement.SelectItem item : stmt.items()) {
            if (item.allColumns() || !(item.expr() instanceof Expr.FunctionCall fn)) {
                return false;
            }
            String name = fn.name().toUpperCase(Locale.ROOT);
            if ("COUNT".equals(name)) {
                if (!fn.star() && (fn.args().size() != 1 || !(fn.args().get(0) instanceof Expr.Literal))) {
                    return false;
                }
            } else if ("MIN".equals(name) || "MAX".equals(name)) {
                if (fn.args().size() != 1 || !(fn.args().get(0) instanceof Expr.ColumnRef ref)) {
                    return false;
                }
                ColumnDefinition col = meta.getColumn(ref.columnName());
                if (col.getType() == DataType.DECIMAL || col.getType() == DataType.DOUBLE) {
                    return false;
                }
                boolean hasLeadIndex = indexes.stream()
                        .anyMatch(idx -> !idx.getColumns().isEmpty()
                                && idx.getColumns().get(0).equalsIgnoreCase(col.getName()));
                if (!hasLeadIndex) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return true;
    }

    private static List<IndexPlanner.SortKey> extractSortKeys(Statement.SelectStmt stmt, TableMetadata meta) {
        List<IndexPlanner.SortKey> keys = new ArrayList<>();
        for (Statement.OrderByItem item : stmt.orderBy()) {
            if (item.expr() instanceof Expr.ColumnRef ref) {
                if (meta.getColumnIndex(ref.columnName()) < 0) {
                    return null;
                }
                keys.add(new IndexPlanner.SortKey(ref.columnName(), item.ascending(), item.nullsFirst()));
            } else {
                return null;
            }
        }
        return keys;
    }

    private static IndexDefinition findIndexByTree(SeonDatabase db, TableMetadata meta, BPlusTree tree) {
        Map<String, BPlusTree> trees = db.getIndexesForTable(meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
            if (trees.get(def.getName().toLowerCase(Locale.ROOT)) == tree) {
                return def;
            }
        }
        return null;
    }

    private static String suggestIndex(TableMetadata meta, Expr where) {
        List<Expr> parts = new ArrayList<>();
        IndexPlanner.flattenAnd(where, parts);
        List<String> eqCols = new ArrayList<>();
        List<String> rangeCols = new ArrayList<>();
        for (Expr p : parts) {
            if (p instanceof Expr.Binary b) {
                String col = null;
                if (b.left() instanceof Expr.ColumnRef r && b.right() instanceof Expr.Literal) {
                    col = r.columnName();
                } else if (b.right() instanceof Expr.ColumnRef r && b.left() instanceof Expr.Literal) {
                    col = r.columnName();
                }
                if (col != null && meta.getColumnIndex(col) >= 0) {
                    if ("=".equals(b.op()) && !eqCols.contains(col)) {
                        eqCols.add(col);
                    } else if ((">".equals(b.op()) || ">=".equals(b.op()) || "<".equals(b.op()) || "<=".equals(b.op()))
                            && !rangeCols.contains(col)) {
                        rangeCols.add(col);
                    }
                }
            }
        }
        List<String> cols = new ArrayList<>(eqCols);
        for (String r : rangeCols) {
            if (!cols.contains(r)) {
                cols.add(r);
                break;
            }
        }
        if (cols.isEmpty()) {
            return null;
        }
        String idxName = "idx_" + meta.getTableName().toLowerCase(Locale.ROOT) + "_"
                + String.join("_", cols).toLowerCase(Locale.ROOT);
        return "권장 인덱스: CREATE INDEX " + idxName + " ON " + meta.getTableName()
                + " (" + String.join(", ", cols) + ");";
    }

    private static Map<String, Object> step(String kind, String title, String badge, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("title", title);
        m.put("badge", badge);
        m.put("detail", detail);
        return m;
    }
}

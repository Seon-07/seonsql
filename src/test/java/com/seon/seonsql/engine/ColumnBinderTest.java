package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ColumnBinderTest {
    /** x: id 0, a 1, c 2, d 3 / y: id 4, a 5, only_y 6. */
    private final RowContext.SchemaLayout layout = new RowContext.SchemaLayout();

    ColumnBinderTest() {
        layout.addTable("t", "x", List.of(column("id", DataType.INT), column("a", DataType.INT), column("c", DataType.VARCHAR), column("d", DataType.DATE)));
        layout.addTable("t2", "y", List.of(column("id", DataType.INT), column("a", DataType.INT), column("only_y", DataType.DOUBLE)));
    }

    @Test
    @DisplayName("이름은 첫 테이블의 번호가 되고, 별칭이 가린 테이블 이름과 없는 이름은 그대로 남는다")
    void namesBecomeSlots() {
        assertEquals(1, slot("A"));
        assertEquals(5, slot("Y.a"));
        assertEquals(6, slot("only_y"));
        assertInstanceOf(Expr.ColumnRef.class, bind("t.a"));
        assertInstanceOf(Expr.ColumnRef.class, bind("nope"));
    }

    @Test
    @DisplayName("두 번 쓴 별칭은 마지막 테이블을 뜻한다")
    void qualifierUsedTwiceMeansTheLastTable() {
        layout.addTable("t3", "x", List.of(column("a", DataType.INT)));

        assertEquals(7, slot("x.a"));
        assertEquals(0, slot("x.id"));
        assertEquals(1, slot("a"));
    }

    @Test
    @DisplayName("이름을 많이 찾아도, 그 뒤에 테이블을 더해도 같은 번호다")
    void manyLookups() {
        for (int i = 0; i < 20; i++) {
            assertEquals(1, slot("a"), "lookup " + i);
            assertEquals(5, slot("y.A"), "lookup " + i);
            assertEquals(-1, layout.tryResolve("x", "only_y"), "lookup " + i);
            assertEquals(-1, layout.tryResolve(null, "nope"), "lookup " + i);
        }
        layout.addTable("t3", "x", List.of(column("a", DataType.INT), column("nope", DataType.INT)));

        assertEquals(1, slot("a"));
        assertEquals(7, slot("x.a"));
        assertEquals(0, slot("x.id"));
        assertEquals(8, slot("nope"));
    }

    @Test
    @DisplayName("바깥 질의의 컬럼은 -1 이고 자기 테이블의 같은 이름이 먼저다")
    void outerColumns() {
        RowContext.SchemaLayout outer = new RowContext.SchemaLayout();
        outer.addTable("o", null, List.of(column("a", DataType.INT), column("v", DataType.INT)));
        RowContext scope = RowContext.boundary(new RowContext(outer, new Value[]{Value.ofInt(7), Value.ofInt(8)}));
        ExprEvaluator evaluator = new ExprEvaluator(null, null, List.of(), scope, new ExprEvaluator.StatementCache());
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        RowContext row = new RowContext(layout, new Value[]{Value.ofInt(1), Value.ofInt(2), Value.NULL, Value.NULL, Value.ofInt(3), Value.ofInt(4), Value.NULL}, scope);

        Expr outerColumn = binder.bind(SqlParser.parseStandaloneExpression("v"));
        assertEquals(-1, assertInstanceOf(Expr.BoundColumn.class, outerColumn).slot());
        assertEquals(List.of(), List.copyOf(scope.getOuterRefs()));
        assertEquals(8, evaluator.eval(outerColumn, row).asInt());
        assertEquals(8, evaluator.eval(outerColumn, row).asInt());
        assertEquals(1, scope.getOuterRefs().size());
        assertEquals(2, evaluator.eval(binder.bind(SqlParser.parseStandaloneExpression("a")), row).asInt());
        // an empty group has no row, so the name can only be the outer column
        assertEquals(7, evaluator.eval(binder.bind(SqlParser.parseStandaloneExpression("a")), null).asInt());
    }

    @Test
    @DisplayName("상수 식은 한 번만 계산하고, 계산이 실패하는 식은 남긴다")
    void constants() {
        assertEquals(new Expr.Literal(Value.ofInt(-5)), bind("-(5)"));
        assertInstanceOf(Expr.Literal.class, bind("CAST('2024-01-05' AS DATE)"));
        assertInstanceOf(Expr.Binary.class, bind("1 / 0"));
        assertInstanceOf(Expr.CastExpr.class, bind("CAST('x' AS INT)"));
    }

    @Test
    @DisplayName("비교할 때마다 바뀔 문자 상수는 미리 바꾸고, 읽을 수 없으면 남긴다")
    void comparedText() {
        assertEquals(DataType.DECIMAL, comparedType("a = '7'"));
        assertEquals(DataType.TIMESTAMP, comparedType("d < '2024-01-05'"));
        assertEquals(DataType.VARCHAR, comparedType("c = '7'"));
        assertEquals(DataType.VARCHAR, comparedType("only_y = '7'"));
        assertEquals(DataType.VARCHAR, comparedType("a = 'x'"));
        assertEquals(DataType.VARCHAR, comparedType("d = '2024-13-01'"));
        assertEquals(DataType.VARCHAR, comparedType("a || '7'"));
    }

    @Test
    @DisplayName("같은 컬럼들을 상수와 비교하는 OR 가지가 여섯이면 한 번에 찾고, 사이에 다른 가지가 있거나 종류가 다르면 남긴다")
    void longOr() {
        String five = "x.id = 1 AND x.a = 1 OR 2 = x.id AND x.a = 2 OR x.id = 3 AND x.a = 3 OR x.id = 4 AND x.a = 4 OR x.id = 5 AND x.a = 5";

        assertInstanceOf(Expr.BoundCall.class, bind("(x.id, x.a) IN ((1, 1), (2, 2), (3, 3), (4, 4), (5, 5), (6, 6))"));
        assertInstanceOf(Expr.BoundCall.class, bind(five + " OR x.id = '6' AND x.a = 6.0"));
        assertInstanceOf(Expr.BoundCall.class, bind("x.a = 1 OR x.a = 2 OR (x.a = 3 OR (x.a = 4 OR (x.a = 5 OR x.a = 6)))"));
        assertInstanceOf(Expr.BoundCall.class, assertInstanceOf(Expr.Binary.class, bind(five + " OR x.id = 6 AND x.a = 6 OR y.a = 1")).left());
        assertInstanceOf(Expr.Binary.class, bind(five));
        for (String other : List.of("x.id = 6", "x.id = 6 AND y.a = 6", "x.id = 6 AND x.a = NULL", "x.id = 6 AND x.a = TRUE", "x.id = 6 AND x.a > 6")) {
            assertInstanceOf(Expr.Binary.class, bind(five + " OR " + other), other);
        }
    }

    @Test
    @DisplayName("하위 질의는 결과를 기억하는 열쇠라서 같은 객체로 남는다")
    void subqueryStaysTheSameObject() {
        Expr.InSubquery written = (Expr.InSubquery) SqlParser.parseStandaloneExpression("a IN (SELECT id FROM t)");

        Expr.InSubquery bound = assertInstanceOf(Expr.InSubquery.class, binder().bind(written));

        assertSame(written.subquery(), bound.subquery());
        assertInstanceOf(Expr.BoundColumn.class, bound.expr());
    }

    @Test
    @DisplayName("읽지 않은 컬럼을 쓰면 NULL 로 넘어가지 않고 멈춘다")
    void columnThatWasNotRead() {
        RowContext row = new RowContext(layout, new Value[layout.size()]);

        assertThrows(IllegalStateException.class, () -> row.getAt(2));
        assertThrows(IllegalStateException.class, () -> row.get("x", "c"));
    }

    @ParameterizedTest
    @DisplayName("문장이 읽는 컬럼 번호")
    @CsvSource(delimiter = ';', value = {
            "SELECT 1 FROM t x JOIN t2 y ON x.id = y.id; {0, 4}",
            "SELECT COUNT(*) FROM t x CROSS JOIN t2 y; {}",
            "SELECT a FROM t x JOIN t2 y ON x.id = y.id WHERE only_y > 1; {0, 1, 4, 6}",
            "SELECT UPPER(c) AS k, SUM(y.a) FROM t x JOIN t2 y ON 1 = 1 GROUP BY k HAVING MAX(x.d) IS NULL ORDER BY MIN(y.id); {2, 3, 4, 5}",
            "SELECT CASE WHEN x.a IN (1, y.a) THEN c END FROM t x JOIN t2 y ON 1 = 1 ORDER BY nope LIMIT 3; {1, 2, 5}",
            "SELECT y.* FROM t x JOIN t2 y ON 1 = 1; {4, 5, 6}",
            "SELECT * FROM t x JOIN t2 y ON 1 = 1; {0, 1, 2, 3, 4, 5, 6}",
            "SELECT x.id FROM t x JOIN t2 y ON 1 = 1 FOR UPDATE; {0, 1, 2, 3, 4, 5, 6}",
            "SELECT x.id FROM t x JOIN t2 y ON 1 = 1 WHERE EXISTS (SELECT 1 FROM t); {0, 1, 2, 3, 4, 5, 6}",
            "SELECT 1 + (SELECT MAX(id) FROM t) FROM t x JOIN t2 y ON 1 = 1; {0, 1, 2, 3, 4, 5, 6}",
            "UPDATE t x SET a = 1; {0, 1, 2, 3, 4, 5, 6}",
            "DELETE FROM t x; {0, 1, 2, 3, 4, 5, 6}"
    })
    void columnsRead(String sql, String expected) {
        assertEquals(expected, ColumnBinder.columnsRead(SqlParser.parse(sql), layout).toString());
    }

    @Test
    @DisplayName("두 번 쓴 별칭은 조인 중에 뜻이 바뀌므로 두 테이블의 컬럼을 모두 읽는다")
    void columnsReadOfAQualifierUsedTwice() {
        layout.addTable("t3", "x", List.of(column("a", DataType.INT)));
        Statement statement = SqlParser.parse("SELECT x.a FROM t x JOIN t2 y ON 1 = 1 JOIN t3 x ON 1 = 1");

        assertEquals("{1, 7}", ColumnBinder.columnsRead(statement, layout).toString());
    }

    private DataType comparedType(String condition) {
        Expr.Binary bound = assertInstanceOf(Expr.Binary.class, bind(condition));
        return assertInstanceOf(Expr.Literal.class, bound.right()).value().getType();
    }

    private int slot(String column) {
        return assertInstanceOf(Expr.BoundColumn.class, bind(column)).slot();
    }

    private Expr bind(String text) {
        return binder().bind(SqlParser.parseStandaloneExpression(text));
    }

    private ColumnBinder binder() {
        return new ColumnBinder(layout, new ExprEvaluator(null, null, List.of()));
    }

    private static ColumnDefinition column(String name, DataType type) {
        return new ColumnDefinition(name, type, true, false, false, false, null, 0, 0, 0);
    }
}

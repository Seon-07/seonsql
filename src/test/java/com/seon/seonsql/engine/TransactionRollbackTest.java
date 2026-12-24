package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.Savepoint.PageImage;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.payload;
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionRollbackTest {
    private SeonDatabase db;

    @BeforeEach
    void setUp() {
        db = new SeonDatabase("rollback-" + UUID.randomUUID(), null, 64);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    @DisplayName("Rolling back two row-moving UPDATEs of one row restores its value, location and PK entry")
    void rollbackOfRepeatedRowMovingUpdate() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, '" + "a".repeat(300) + "'), (2, '" + "b".repeat(3000) + "')");
        RecordId original = pkRid(db, "t", 1);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE t SET v = '" + "c".repeat(1500) + "' WHERE id = 1");
        RecordId firstMove = pkRid(db, "t", 1);
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, '" + "d".repeat(2300) + "')");
        exec(db, tx, "UPDATE t SET v = '" + "e".repeat(2000) + "' WHERE id = 1");
        RecordId secondMove = pkRid(db, "t", 1);
        assertNotEquals(original.pageId(), firstMove.pageId(), "precondition: first UPDATE moves the row");
        assertNotEquals(firstMove, secondMove, "precondition: second UPDATE moves the row again");

        // when
        db.rollback(tx);

        // then
        assertEquals(List.of("1:300", "2:3000"), rows(db, "SELECT id, LENGTH(v) FROM t ORDER BY id"));
        assertEquals(List.of("a".repeat(300)), rows(db, "SELECT v FROM t WHERE id = 1"));
        assertEquals(original, pkRid(db, "t", 1));
    }

    @Test
    @DisplayName("Rolling back UPDATE followed by DELETE of the same row brings back the pre-UPDATE value once")
    void rollbackOfUpdateThenDelete() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'before'), (2, 'other')");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE t SET v = 'after' WHERE id = 1");
        exec(db, tx, "DELETE FROM t WHERE id = 1");

        // when
        db.rollback(tx);

        // then
        assertEquals(List.of("1:before", "2:other"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("before"), rows(db, "SELECT v FROM t WHERE id = 1"));
    }

    @Test
    @DisplayName("Rolling back INSERTs that allocated new pages restores the table page list")
    void rollbackOfInsertThatAllocatedPages() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(500))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (0, 'seed')");
        List<Integer> pagesBefore = db.getCatalog().getTable("t").getPageIds();
        Transaction tx = db.beginTransaction();
        for (int i = 1; i <= 40; i++) {
            exec(db, tx, "INSERT INTO t (id, v) VALUES (" + i + ", '" + "x".repeat(400) + "')");
        }
        assertTrue(db.getCatalog().getTable("t").getPageIds().size() > pagesBefore.size(), "precondition: pages allocated");

        // when
        db.rollback(tx);

        // then
        assertEquals(pagesBefore, db.getCatalog().getTable("t").getPageIds());
        assertEquals(List.of("1"), rows(db, "SELECT COUNT(*) FROM t"));
        assertEquals(1, autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'again')").getUpdateCount());
    }

    @Test
    @DisplayName("Rolling back CREATE/DROP/ALTER TABLE, CREATE/DROP INDEX and CREATE SEQUENCE undoes all of them")
    void rollbackOfDdl() {
        // given
        autocommit(db, "CREATE TABLE kept (id INT PRIMARY KEY, name VARCHAR(20))");
        autocommit(db, "CREATE TABLE doomed (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO kept (id, name) VALUES (1, 'kim'), (2, 'lee')");
        autocommit(db, "INSERT INTO doomed (id) VALUES (7)");
        autocommit(db, "CREATE INDEX ix_name ON kept (name)");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "CREATE TABLE fresh (id INT)");
        exec(db, tx, "DROP TABLE doomed");
        exec(db, tx, "ALTER TABLE kept ADD COLUMN age INT");
        exec(db, tx, "CREATE INDEX ix_age ON kept (age)");
        exec(db, tx, "DROP INDEX ix_name");
        exec(db, tx, "CREATE SEQUENCE seq_tx");

        // when
        db.rollback(tx);

        // then
        assertAll(
                () -> assertFalse(db.getCatalog().hasTable("fresh")),
                () -> assertEquals(List.of("7"), rows(db, "SELECT id FROM doomed")),
                () -> assertThrows(SeonSqlException.class, () -> autocommit(db, "INSERT INTO doomed (id) VALUES (7)")),
                () -> assertEquals(-1, db.getCatalog().getTable("kept").getColumnIndex("age")),
                () -> assertEquals(List.of("ix_name"),
                        db.getCatalog().getTable("kept").getIndexes().stream().map(IndexDefinition::getName).toList()),
                () -> assertTrue(db.getIndexesForTable("kept").containsKey("ix_name")),
                () -> assertFalse(db.getIndexesForTable("kept").containsKey("ix_age")),
                () -> assertFalse(db.getCatalog().hasSequence("seq_tx")),
                () -> assertEquals(List.of("lee"), rows(db, "SELECT name FROM kept WHERE name = 'lee'")),
                () -> assertEquals(List.of("1:kim", "2:lee"), rows(db, "SELECT id, name FROM kept ORDER BY id"))
        );
    }

    @Test
    @DisplayName("Sequence and IDENTITY values consumed by a rolled back transaction stay consumed")
    void rollbackKeepsSequenceAndIdentityValues() {
        // given
        autocommit(db, "CREATE SEQUENCE s");
        autocommit(db, "CREATE TABLE items (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(10))");
        autocommit(db, "INSERT INTO items (name) VALUES ('first')");
        rows(db, "SELECT NEXT VALUE FOR s");
        Transaction tx = db.beginTransaction();
        String rolledBackValue = exec(db, tx, "SELECT NEXT VALUE FOR s").getRows().get(0)[0].asString();
        assertEquals(2L, exec(db, tx, "INSERT INTO items (name) VALUES ('ghost')").getGeneratedKeys().get(0).asLong());

        // when
        db.rollback(tx);

        // then
        assertEquals("2", rolledBackValue);
        assertEquals(List.of("3"), rows(db, "SELECT NEXT VALUE FOR s"));
        assertEquals(3L, autocommit(db, "INSERT INTO items (name) VALUES ('second')").getGeneratedKeys().get(0).asLong());
        assertEquals(List.of("1:first", "3:second"), rows(db, "SELECT id, name FROM items ORDER BY id"));
    }

    @Test
    @DisplayName("Rolling back DDL with DROP and re-CREATE SEQUENCE brings the old sequence back without reissuing any value")
    void rollbackOfDdlKeepsSequenceValuesHandedOutMeanwhile() {
        // given
        autocommit(db, "CREATE SEQUENCE s");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "CREATE TABLE fresh (id INT)");
        List<String> fromOtherTransaction = rows(db, "SELECT NEXT VALUE FOR s");
        String fromWriter = exec(db, tx, "SELECT NEXT VALUE FOR s").getRows().get(0)[0].asString();
        exec(db, tx, "DROP SEQUENCE s");
        exec(db, tx, "CREATE SEQUENCE s START WITH 1");
        exec(db, tx, "SELECT NEXT VALUE FOR s");
        exec(db, tx, "CREATE SEQUENCE born");

        // when
        db.rollback(tx);

        // then
        assertEquals(List.of("1"), fromOtherTransaction);
        assertEquals("2", fromWriter);
        assertEquals(List.of("3"), rows(db, "SELECT NEXT VALUE FOR s"));
        assertFalse(db.getCatalog().hasSequence("born"));
        assertFalse(db.getCatalog().hasTable("fresh"));
    }

    @Test
    @DisplayName("Pages changed by the first DDL statement of a transaction keep one before-image shared by the transaction and statement scopes")
    void transactionAndStatementScopesShareOneBeforeImage() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        Transaction seed = db.beginTransaction();
        insertRange(db, seed, "t", 1, 100, "base");
        db.commit(seed);
        Transaction tx = db.beginTransaction();
        db.beginStatement(tx);

        // when
        exec(db, tx, "ALTER TABLE t ADD COLUMN extra INT DEFAULT 1");
        Map<Integer, PageImage> txImages = new HashMap<>(tx.getTxScope().getPageImages());
        Map<Integer, PageImage> statementImages = new HashMap<>(tx.getStatementScope().getPageImages());
        db.endStatement(tx, true);
        db.rollback(tx);

        // then
        assertTrue(txImages.size() > 1, "precondition: the ALTER TABLE changes several pages");
        assertEquals(txImages.keySet(), statementImages.keySet());
        for (Map.Entry<Integer, PageImage> image : txImages.entrySet()) {
            assertSame(image.getValue(), statementImages.get(image.getKey()), "page " + image.getKey());
        }
        assertEquals(List.of(payload("base", 7)), rows(db, "SELECT v FROM t WHERE id = 7"));
    }

    @Test
    @DisplayName("A multi-row INSERT failing on its third row is undone alone; the transaction goes on and commits")
    void failedStatementIsUndoneButTransactionContinues() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (1, 'a'), (2, 'b')");

        // when
        SeonSqlException failure = assertThrows(SeonSqlException.class,
                () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 'c'), (4, 'd'), (1, 'dup')"));
        exec(db, tx, "INSERT INTO t (id, v) VALUES (5, 'e')");
        db.commit(tx);

        // then
        assertEquals(SqlState.UNIQUE_VIOLATION, failure.getSqlState());
        assertEquals(List.of("1:a", "2:b", "5:e"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(), rows(db, "SELECT v FROM t WHERE id = 3"));
        assertEquals(1, autocommit(db, "INSERT INTO t (id, v) VALUES (3, 'again')").getUpdateCount());
    }
}

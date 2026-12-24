package com.seon.seonsql.engine;

import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** Engine-level helpers that drive SeonDatabase without the JDBC layer. */
final class EngineTestSupport {
    private EngineTestSupport() {
    }

    static QueryResult exec(SeonDatabase db, Transaction tx, String sql) {
        return new QueryExecutor(db).executeSql(sql, tx, List.of());
    }

    static QueryResult autocommit(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        try {
            QueryResult result = exec(db, tx, sql);
            db.commit(tx);
            return result;
        } catch (RuntimeException e) {
            db.rollback(tx);
            throw e;
        }
    }

    static List<String> rows(SeonDatabase db, String sql) {
        List<String> out = new ArrayList<>();
        for (Value[] row : autocommit(db, sql).getRows()) {
            StringJoiner joined = new StringJoiner(":");
            for (Value v : row) {
                joined.add(v == null || v.isNull() ? "null" : v.asString());
            }
            out.add(joined.toString());
        }
        return out;
    }

    static RecordId pkRid(SeonDatabase db, String table, int id) {
        List<RecordId> rids = db.getIndexesForTable(table).get("__pk").get(new IndexKey(Value.ofInt(id)));
        return rids.isEmpty() ? null : rids.get(0);
    }

    static String payload(String tag, int id) {
        return tag + "-" + id + "-" + "x".repeat(150);
    }

    static void insertRange(SeonDatabase db, Transaction tx, String table, int fromId, int toId, String tag) {
        for (int start = fromId; start <= toId; start += 50) {
            StringJoiner values = new StringJoiner(", ");
            for (int id = start; id <= Math.min(toId, start + 49); id++) {
                values.add("(" + id + ", '" + payload(tag, id) + "')");
            }
            exec(db, tx, "INSERT INTO " + table + " (id, v) VALUES " + values);
        }
    }
}

package com.seon.seonsql.support;

import com.seon.seonsql.engine.QueryExecutor;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.tx.Transaction;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A separate JVM that opens a file database and keeps it open until closed or killed. */
public final class ChildDatabase implements AutoCloseable {
    private static final String MARKER = "child-database ";
    private static final long TIMEOUT_SECONDS = 30;

    private final Process process;
    private final String outcome;

    private ChildDatabase(Process process, String outcome) {
        this.process = process;
        this.outcome = outcome;
    }

    /** @param sql statements the child commits one by one after a successful open */
    public static ChildDatabase open(Path basePath, String... sql) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dseonsql.banner.disabled=true",
                "-cp", System.getProperty("java.class.path"),
                ChildDatabase.class.getName(), basePath.toString()));
        command.addAll(List.of(sql));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            String outcome = CompletableFuture.supplyAsync(() -> readOutcome(process.inputReader()))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return new ChildDatabase(process, outcome);
        } catch (Exception | Error e) {
            process.destroyForcibly();
            throw e;
        }
    }

    /** Opens and closes the database in a child JVM. */
    public static String tryOpen(Path basePath) throws Exception {
        try (ChildDatabase child = open(basePath)) {
            return child.outcome();
        }
    }

    /** @return OPENED, or REFUSED followed by the SQLSTATE and the message */
    public String outcome() {
        return outcome;
    }

    public long pid() {
        return process.pid();
    }

    public void kill() throws InterruptedException {
        process.destroyForcibly();
        awaitExit();
    }

    @Override
    public void close() throws Exception {
        process.getOutputStream().close();
        awaitExit();
    }

    private void awaitExit() throws InterruptedException {
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("child JVM " + process.pid() + " did not exit in time");
        }
    }

    private static String readOutcome(BufferedReader output) {
        List<String> other = new ArrayList<>();
        try {
            String line;
            while ((line = output.readLine()) != null) {
                if (line.startsWith(MARKER)) {
                    return line.substring(MARKER.length());
                }
                other.add(line);
            }
        } catch (IOException e) {
            other.add(e.toString());
        }
        throw new IllegalStateException("child JVM ended without an outcome: " + other);
    }

    public static void main(String[] args) throws IOException {
        SeonDatabase db;
        try {
            db = new SeonDatabase("child", Path.of(args[0]), 16);
        } catch (SeonSqlException e) {
            System.out.println(MARKER + "REFUSED " + e.getSqlState().getCode() + " " + e.getMessage());
            return;
        }
        try (db) {
            for (String sql : List.of(args).subList(1, args.length)) {
                Transaction tx = db.beginTransaction();
                new QueryExecutor(db).executeSql(sql, tx, List.of());
                db.commit(tx);
            }
            System.out.println(MARKER + "OPENED");
            // ends with the parent too: its death closes the pipe
            System.in.read();
        }
    }
}

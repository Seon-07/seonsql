package com.seon.seonsql.support;

import com.seon.seonsql.net.SeonServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A separate JVM that serves a database over TCP until it is asked to exit normally. */
public final class ChildServer implements AutoCloseable {
    private static final String MARKER = "child-server ";
    private static final long TIMEOUT_SECONDS = 30;

    private final Process process;
    private final int port;

    private ChildServer(Process process, int port) {
        this.process = process;
        this.port = port;
    }

    /**
     * @param env where the child finds its server password
     * @param sql statements the child commits one by one before it reports its port
     */
    public static ChildServer start(String url, String zone, Map<String, String> env, String... sql) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dseonsql.banner.disabled=true", "-Duser.timezone=" + zone,
                "-cp", System.getProperty("java.class.path"),
                ChildServer.class.getName(), url + ";server=true;serverPort=0"));
        command.addAll(List.of(sql));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(env);
        Process process = builder.start();
        try {
            int port = CompletableFuture.supplyAsync(() -> readPort(process.inputReader()))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return new ChildServer(process, port);
        } catch (Exception | Error e) {
            process.destroyForcibly();
            throw e;
        }
    }

    public int port() {
        return port;
    }

    /** Ends the child's main method and waits for its shutdown hook; returns what it still printed. */
    public String exit() throws Exception {
        process.getOutputStream().close();
        try {
            return CompletableFuture.supplyAsync(() -> String.join("\n", process.inputReader().lines().toList()))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            process.destroyForcibly();
            throw e;
        }
    }

    @Override
    public void close() throws Exception {
        process.getOutputStream().close();
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("child JVM " + process.pid() + " did not exit in time");
        }
    }

    private static int readPort(BufferedReader output) {
        List<String> other = new ArrayList<>();
        try {
            String line;
            while ((line = output.readLine()) != null) {
                if (line.startsWith(MARKER)) {
                    return Integer.parseInt(line.substring(MARKER.length()));
                }
                other.add(line);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalStateException("child JVM ended without a port: " + other);
    }

    public static void main(String[] args) throws Exception {
        TestDb.license();
        try (Connection conn = DriverManager.getConnection(args[0], "child", TestDb.license());
             Statement st = conn.createStatement()) {
            for (String sql : List.of(args).subList(1, args.length)) {
                st.execute(sql);
            }
            System.out.println(MARKER + SeonServer.port());
            // ends with the parent too: its death closes the pipe
            System.in.read();
        }
    }
}

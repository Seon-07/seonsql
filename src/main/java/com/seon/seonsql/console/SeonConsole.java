package com.seon.seonsql.console;

import com.seon.seonsql.engine.DatabaseRegistry;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded zero-dependency web console for SeonSQL.
 * Starts automatically when any connection enables {@code console=true}, and stops when the last exposed database closes.
 */
public final class SeonConsole {
    private static final String CONSOLE_HTML_RESOURCE = "/META-INF/seonsql/console.html";
    private static final String SESSION_COOKIE = "SeonConsoleSession";
    private static final String CSRF_HEADER = "X-SeonSQL-Console";
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final System.Logger LOG = System.getLogger(SeonConsole.class.getName());

    // guarded by SeonConsole.class
    private static SeonConsole current;

    static {
        DatabaseRegistry.addCloseListener(new DatabaseRegistry.CloseListener() {
            @Override
            public void beforeClose(String canonicalKey) {
                withdraw(canonicalKey);
            }

            @Override
            public void beforeCloseAll() {
                withdraw(null);
            }
        });
    }

    private final InetAddress host;
    private final int configuredPort;
    private final byte[] passwordUtf8;
    private final HttpServer server;
    private final ExecutorService executor;
    private final byte[] htmlAsset;
    private final Map<String, Exposure> exposures = new ConcurrentHashMap<>();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private SeonConsole(ConsoleConfig config) {
        this.host = config.host();
        this.configuredPort = config.port();
        this.passwordUtf8 = config.password() == null ? null : new String(config.password()).getBytes(StandardCharsets.UTF_8);
        this.htmlAsset = loadHtmlAsset();
        try {
            this.server = HttpServer.create(new InetSocketAddress(host, configuredPort), 32);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT,
                    "Cannot start SeonSQL Console on " + host.getHostAddress() + ":" + configuredPort + ": " + e.getMessage(), e);
        }
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "seonsql-console");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handleRoot);
        this.server.createContext("/api/", this::handleApi);
        this.server.start();
        LOG.log(System.Logger.Level.INFO, "SeonSQL Console ready at " + buildUrl());
        if (!host.isLoopbackAddress()) {
            LOG.log(System.Logger.Level.WARNING,
                    "SeonSQL Console is bound to a non-loopback address without TLS; prefer 127.0.0.1 with an SSH tunnel");
        }
    }

    /** Exposes an open database on the embedded web console, starting the HTTP server for the first one. */
    public static synchronized void expose(ConsoleConfig config, String canonicalKey, Path basePath) {
        if (join(config, canonicalKey)) {
            return;
        }
        String name = ConsoleApi.normalizeDbName(config.name());
        if (current == null) {
            current = new SeonConsole(config);
        } else {
            current.checkSettings(config);
            if (current.exposures.containsKey(name)) {
                throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE,
                        "Another database is already exposed on SeonSQL Console as '" + name
                                + "'; use the consoleName option to choose a distinct name");
            }
        }
        current.exposures.put(name, new Exposure(name, canonicalKey, basePath));
    }

    public static synchronized boolean isServing(String canonicalKey) {
        return current != null
                && current.exposures.values().stream().anyMatch(e -> e.canonicalKey.equals(canonicalKey));
    }

    public static synchronized boolean join(ConsoleConfig config, String canonicalKey) {
        if (current == null) {
            return false;
        }
        for (Exposure exposure : current.exposures.values()) {
            if (exposure.canonicalKey.equals(canonicalKey)) {
                current.checkSettings(config);
                if (config.name() != null && !exposure.name.equals(ConsoleApi.normalizeDbName(config.name()))) {
                    throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE,
                            "This database is already on SeonSQL Console as '" + exposure.name
                                    + "', not as '" + config.name() + "'");
                }
                return true;
            }
        }
        return false;
    }

    /** @return listening port, or -1 while the console is stopped */
    public static synchronized int port() {
        return current == null ? -1 : current.server.getAddress().getPort();
    }

    /** @return base URL such as {@code http://127.0.0.1:18082}, or null while stopped */
    public static synchronized String url() {
        return current == null ? null : current.buildUrl();
    }

    static synchronized void withdraw(String canonicalKey) {
        if (current == null) {
            return;
        }
        if (canonicalKey == null) {
            current.exposures.clear();
        } else {
            current.exposures.values().removeIf(e -> e.canonicalKey.equals(canonicalKey));
        }
        if (current.exposures.isEmpty()) {
            SeonConsole stopping = current;
            current = null;
            stopping.shutdown();
        }
    }

    private void checkSettings(ConsoleConfig config) {
        boolean sameHost = config.host() == null || host.equals(config.host());
        boolean samePort = config.port() < 0 || configuredPort == config.port();
        boolean samePassword = config.password() == null
                || (passwordUtf8 != null && MessageDigest.isEqual(passwordUtf8,
                new String(config.password()).getBytes(StandardCharsets.UTF_8)));
        if (!sameHost || !samePort || !samePassword) {
            throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE,
                    "SeonSQL Console is already running in this JVM with a different consoleHost, consolePort or consolePassword");
        }
    }

    private String buildUrl() {
        String addr = host.getHostAddress();
        if (addr.contains(":")) {
            addr = "[" + addr + "]";
        }
        return "http://" + addr + ":" + server.getAddress().getPort();
    }

    private void shutdown() {
        try {
            server.stop(0);
        } finally {
            executor.shutdownNow();
        }
        LOG.log(System.Logger.Level.INFO, "SeonSQL Console stopped");
    }

    private void handleRoot(HttpExchange ex) throws IOException {
        try {
            addSecurityHeaders(ex);
            String path = ex.getRequestURI().getPath();
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, Map.of("error", "Method not allowed"));
                return;
            }
            if (!"/".equals(path) && !"/index.html".equals(path)) {
                sendJson(ex, 404, Map.of("error", "Not found"));
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, htmlAsset.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(htmlAsset);
            }
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Console root handler error", e);
            sendErrorSafe(ex, 500, "Internal console error");
        }
    }

    private void handleApi(HttpExchange ex) throws IOException {
        try {
            addSecurityHeaders(ex);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = ex.getRequestURI().getPath();

            if (("POST".equals(method) || "DELETE".equals(method))
                    && !"1".equals(ex.getRequestHeaders().getFirst(CSRF_HEADER))) {
                sendJson(ex, 403, Map.of("error", "Missing required " + CSRF_HEADER + " header"));
                return;
            }

            if ("GET".equals(method) && "/api/info".equals(path)) {
                handleInfo(ex);
                return;
            }
            if ("POST".equals(method) && "/api/login".equals(path)) {
                handleLogin(ex);
                return;
            }
            if ("POST".equals(method) && "/api/logout".equals(path)) {
                handleLogout(ex);
                return;
            }

            if (!isAuthenticated(ex)) {
                sendJson(ex, 401, Map.of("error", "Authentication required", "authRequired", true));
                return;
            }

            // /api/db/{name}/...
            if (!path.startsWith("/api/db/")) {
                sendJson(ex, 404, Map.of("error", "Unknown API endpoint"));
                return;
            }
            String rest = path.substring("/api/db/".length());
            String[] parts = rest.split("/");
            if (parts.length < 2) {
                sendJson(ex, 404, Map.of("error", "Invalid database endpoint"));
                return;
            }
            String dbName = ConsoleApi.normalizeDbName(urlDecode(parts[0]));
            Exposure exposure = exposures.get(dbName);
            if (exposure == null) {
                sendJson(ex, 404, Map.of("error", "Database not found: " + dbName));
                return;
            }
            SeonDatabase db = DatabaseRegistry.getOrOpen(exposure.canonicalKey, exposure.basePath);
            if (db.isClosed()) {
                sendJson(ex, 503, Map.of("error", "Database is closed"));
                return;
            }

            String action = parts[1];
            if ("GET".equals(method) && "schema".equals(action) && parts.length == 2) {
                sendJson(ex, 200, ConsoleApi.buildSchema(db));
            } else if ("POST".equals(method) && "query".equals(action) && parts.length == 2) {
                Map<String, Object> body = ConsoleJson.parseObject(readBody(ex));
                String sql = body.get("sql") instanceof String s ? s : "";
                int maxRows = body.get("maxRows") instanceof Number n ? n.intValue() : 500;
                sendJson(ex, 200, ConsoleApi.executeQuery(db, sql, maxRows));
            } else if ("POST".equals(method) && "explain".equals(action) && parts.length == 2) {
                Map<String, Object> body = ConsoleJson.parseObject(readBody(ex));
                String sql = body.get("sql") instanceof String s ? s : "";
                boolean analyze = Boolean.TRUE.equals(body.get("analyze"));
                sendJson(ex, 200, ConsoleApi.explain(db, sql, analyze));
            } else if ("GET".equals(method) && "monitor".equals(action) && parts.length == 2) {
                sendJson(ex, 200, ConsoleApi.buildMonitor(db));
            } else if ("GET".equals(method) && "snapshots".equals(action) && parts.length == 2) {
                sendJson(ex, 200, ConsoleApi.listSnapshots(db));
            } else if ("POST".equals(method) && "snapshots".equals(action) && parts.length == 2) {
                Map<String, Object> body = ConsoleJson.parseObject(readBody(ex));
                String snapName = body.get("name") instanceof String s ? s : "";
                sendJson(ex, 200, ConsoleApi.createSnapshot(db, snapName));
            } else if ("POST".equals(method) && "snapshots".equals(action) && parts.length == 4 && "restore".equals(parts[3])) {
                String snapName = urlDecode(parts[2]);
                sendJson(ex, 200, ConsoleApi.restoreSnapshot(db, snapName));
            } else if ("DELETE".equals(method) && "snapshots".equals(action) && parts.length == 3) {
                String snapName = urlDecode(parts[2]);
                sendJson(ex, 200, ConsoleApi.deleteSnapshot(db, snapName));
            } else if ("POST".equals(method) && "checkpoint".equals(action) && parts.length == 2) {
                sendJson(ex, 200, ConsoleApi.checkpoint(db, exposure.basePath));
            } else if ("GET".equals(method) && "table".equals(action) && parts.length == 4) {
                String tableName = urlDecode(parts[2]);
                String sub = parts[3];
                if ("rows".equals(sub)) {
                    Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
                    int limit = parseInt(q.get("limit"), 50);
                    int offset = parseInt(q.get("offset"), 0);
                    sendJson(ex, 200, ConsoleApi.browseTable(
                            db, tableName, limit, offset,
                            q.get("orderBy"), q.get("dir"), q.get("filterCol"), q.get("filterVal")));
                } else if ("ddl".equals(sub)) {
                    sendJson(ex, 200, ConsoleApi.buildDdl(db, tableName));
                } else {
                    sendJson(ex, 404, Map.of("error", "Unknown table action: " + sub));
                }
            } else {
                sendJson(ex, 404, Map.of("error", "Unknown endpoint: " + method + " " + path));
            }
        } catch (IllegalArgumentException | SeonSqlException e) {
            sendJson(ex, 400, Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Console API error on " + ex.getRequestURI(), e);
            sendErrorSafe(ex, 500, e.getMessage() == null ? "Internal error" : e.getMessage());
        }
    }

    private void handleInfo(HttpExchange ex) throws IOException {
        boolean authRequired = passwordUtf8 != null;
        boolean authenticated = isAuthenticated(ex);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", "3.3.0");
        out.put("authRequired", authRequired);
        out.put("authenticated", authenticated);
        out.put("url", buildUrl());
        List<Map<String, Object>> dbs = new ArrayList<>();
        if (authenticated) {
            List<Exposure> sorted = new ArrayList<>(exposures.values());
            sorted.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
            for (Exposure e : sorted) {
                try {
                    SeonDatabase db = DatabaseRegistry.getOrOpen(e.canonicalKey, e.basePath);
                    if (!db.isClosed()) {
                        dbs.add(ConsoleApi.buildDbSummary(e.name, db, e.basePath));
                    }
                } catch (Exception ignored) {
                }
            }
        }
        out.put("databases", dbs);
        sendJson(ex, 200, out);
    }

    private void handleLogin(HttpExchange ex) throws IOException {
        if (passwordUtf8 == null) {
            sendJson(ex, 200, Map.of("ok", true));
            return;
        }
        Map<String, Object> body = ConsoleJson.parseObject(readBody(ex));
        String candidate = body.get("password") instanceof String s ? s : "";
        byte[] candidateBytes = candidate.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(passwordUtf8, candidateBytes)) {
            sendJson(ex, 401, Map.of("error", "Invalid console password"));
            return;
        }
        byte[] tokenBytes = new byte[24];
        random.nextBytes(tokenBytes);
        String token = HexFormat.of().formatHex(tokenBytes);
        sessions.put(token, System.currentTimeMillis() + 12L * 3600_000L);
        ex.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=" + token + "; HttpOnly; SameSite=Strict; Path=/");
        sendJson(ex, 200, Map.of("ok", true));
    }

    private void handleLogout(HttpExchange ex) throws IOException {
        String token = readSessionCookie(ex);
        if (token != null) {
            sessions.remove(token);
        }
        ex.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=; Max-Age=0; HttpOnly; SameSite=Strict; Path=/");
        sendJson(ex, 200, Map.of("ok", true));
    }

    private boolean isAuthenticated(HttpExchange ex) {
        if (passwordUtf8 == null) {
            return true;
        }
        String token = readSessionCookie(ex);
        if (token == null) {
            return false;
        }
        Long exp = sessions.get(token);
        if (exp == null || exp < System.currentTimeMillis()) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    private static String readSessionCookie(HttpExchange ex) {
        List<String> cookies = ex.getRequestHeaders().get("Cookie");
        if (cookies == null) {
            return null;
        }
        for (String header : cookies) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith(SESSION_COOKIE + "=")) {
                    return trimmed.substring((SESSION_COOKIE + "=").length());
                }
            }
        }
        return null;
    }

    private static void addSecurityHeaders(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            byte[] bytes = is.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Request body too large");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] body = ConsoleJson.stringify(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static void sendErrorSafe(HttpExchange ex, int status, String message) {
        try {
            sendJson(ex, status, Map.of("error", message));
        } catch (IOException ignored) {
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            }
        }
        return map;
    }

    private static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static byte[] loadHtmlAsset() {
        try (InputStream is = SeonConsole.class.getResourceAsStream(CONSOLE_HTML_RESOURCE)) {
            if (is == null) {
                throw new IllegalStateException("Missing console asset: " + CONSOLE_HTML_RESOURCE);
            }
            return is.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load SeonSQL Console UI", e);
        }
    }

    /** Standalone CLI launcher: {@code java -cp seonsql.jar com.seon.seonsql.console.SeonConsole --url jdbc:seonsql:file:./data/zest} */
    public static void main(String[] args) throws Exception {
        String url = null;
        int port = ConsoleConfig.DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--url".equals(args[i]) && i + 1 < args.length) {
                url = args[++i];
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            }
        }
        if (url == null || url.isBlank()) {
            System.err.println("Usage: SeonConsole --url jdbc:seonsql:file:./path/to/db [--port 18082]");
            System.exit(1);
        }
        String connectUrl = url.contains("console=") ? url : url + ";console=true;consolePort=" + port;
        try (Connection ignored = DriverManager.getConnection(connectUrl)) {
            System.out.println("SeonSQL Console running at " + url() + " (Press Ctrl+C to stop)");
            Thread.currentThread().join();
        }
    }

    record Exposure(String name, String canonicalKey, Path basePath) {
    }
}

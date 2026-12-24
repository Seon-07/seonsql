package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Remote access settings of one embedded connect call. */
public final class ServerConfig {
    public static final int DEFAULT_PORT = 17432;
    private static final int MIN_PASSWORD_LENGTH = 12;

    private final InetAddress host;
    private final int port;
    private final String name;
    private final long idleTxTimeoutMs;
    private final long idleTimeoutMs;
    private final char[] password;

    private ServerConfig(InetAddress host, int port, String name, long idleTxTimeoutMs, long idleTimeoutMs, char[] password) {
        this.host = host;
        this.port = port;
        this.name = name;
        this.idleTxTimeoutMs = idleTxTimeoutMs;
        this.idleTimeoutMs = idleTimeoutMs;
        this.password = password;
    }

    /**
     * Reads URL options (lower-case keys) first, then {@code -Dseonsql.*}; the password has more sources.
     * @return null while the server option is off, which is the default
     * @throws SeonSqlException 28000 without a password or for a short one, HY024 malformed value, 08001 unknown host
     */
    public static ServerConfig resolve(Properties info, Map<String, String> options, String defaultName) {
        if (!isEnabled(options)) {
            return null;
        }

        String password = firstNonBlank(options.get("serverpassword"),
                info == null ? null : info.getProperty("serverPassword"), System.getProperty("seonsql.serverPassword"));
        if (password == null) {
            password = readPasswordFile(System.getProperty("seonsql.serverPasswordFile"));
        }
        if (password == null) {
            password = firstNonBlank(System.getenv("SEONSQL_SERVER_PASSWORD"));
        }
        if (password == null) {
            password = readPasswordFile(System.getenv("SEONSQL_SERVER_PASSWORD_FILE"));
        }
        if (password == null) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "server=true needs a server password: set "
                    + "SEONSQL_SERVER_PASSWORD, -Dseonsql.serverPassword or the serverPassword option");
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                    "The server password must have at least " + MIN_PASSWORD_LENGTH + " characters");
        }

        String hostName = setting(options, "serverHost");
        InetAddress host;
        try {
            host = hostName == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(hostName);
        } catch (UnknownHostException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT, "Unknown serverHost: " + hostName, e);
        }
        String name = firstNonBlank(setting(options, "serverName"), defaultName);
        return new ServerConfig(host, (int) number(setting(options, "serverPort"), "serverPort", DEFAULT_PORT, 65_535), name,
                number(setting(options, "serverIdleTxTimeoutMs"), "serverIdleTxTimeoutMs", 300_000L, Integer.MAX_VALUE),
                number(setting(options, "serverIdleTimeoutMs"), "serverIdleTimeoutMs", 1_800_000L, Integer.MAX_VALUE),
                password.toCharArray());
    }

    /** @throws SeonSqlException HY024 for a server option other than true and false */
    public static boolean isEnabled(Map<String, String> options) {
        String enabled = setting(options, "server");
        if (enabled != null && !"true".equalsIgnoreCase(enabled) && !"false".equalsIgnoreCase(enabled)) {
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT, "server must be true or false: " + enabled);
        }
        return "true".equalsIgnoreCase(enabled);
    }

    /**
     * Only what the URL itself says, for a database that is served already; the rest is null or -1.
     * @throws SeonSqlException HY024 for a malformed number
     */
    public static ServerConfig ofUrl(Map<String, String> options) {
        String hostName = firstNonBlank(options.get("serverhost"));
        InetAddress host = null;
        try {
            host = hostName == null ? null : InetAddress.getByName(hostName);
        } catch (UnknownHostException ignored) {
            // a failed lookup proves no conflict with the running server
        }
        String password = firstNonBlank(options.get("serverpassword"));
        return new ServerConfig(host, (int) number(options.get("serverport"), "serverPort", -1, 65_535),
                firstNonBlank(options.get("servername")),
                number(options.get("serveridletxtimeoutms"), "serverIdleTxTimeoutMs", -1, Integer.MAX_VALUE),
                number(options.get("serveridletimeoutms"), "serverIdleTimeoutMs", -1, Integer.MAX_VALUE),
                password == null ? null : password.toCharArray());
    }

    private static String setting(Map<String, String> options, String name) {
        return firstNonBlank(options.get(name.toLowerCase(Locale.ROOT)), System.getProperty("seonsql." + name));
    }

    private static long number(String text, String name, long defaultValue, long max) {
        if (text == null || text.isBlank()) {
            return defaultValue;
        }
        long value = -1;
        try {
            value = Long.parseLong(text.trim());
        } catch (NumberFormatException ignored) {
        }
        if (value < 0 || value > max) {
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT, name + " must be a number from 0 to " + max + ": " + text);
        }
        return value;
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    /** @throws SeonSqlException 28000 naming only the failure type; the path and cause stay out of logs */
    private static String readPasswordFile(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            return firstNonBlank(Files.readString(Path.of(path), StandardCharsets.UTF_8).strip());
        } catch (IOException | RuntimeException e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                    "Failed to read the server password file (" + e.getClass().getSimpleName() + ")");
        }
    }

    InetAddress host() {
        return host;
    }

    /** @return 0 for a random port */
    int port() {
        return port;
    }

    String name() {
        return name;
    }

    /** @return 0 when an idle transaction may hold the writer forever */
    long idleTxTimeoutMs() {
        return idleTxTimeoutMs;
    }

    /** @return 0 when a session that holds no writer may stay silent forever */
    long idleTimeoutMs() {
        return idleTimeoutMs;
    }

    char[] password() {
        return password;
    }

    @Override
    public String toString() {
        return "ServerConfig[host=" + host + ", port=" + port + ", name=" + name + ", idleTxTimeoutMs=" + idleTxTimeoutMs
                + ", idleTimeoutMs=" + idleTimeoutMs + ", password=***]";
    }
}

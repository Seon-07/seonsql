package com.seon.seonsql.console;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Embedded web console settings for one SeonSQL database connection. */
public final class ConsoleConfig {
    public static final int DEFAULT_PORT = 18082;
    private static final int MIN_REMOTE_PASSWORD_LENGTH = 8;

    private final InetAddress host;
    private final int port;
    private final String name;
    private final char[] password;

    private ConsoleConfig(InetAddress host, int port, String name, char[] password) {
        this.host = host;
        this.port = port;
        this.name = name;
        this.password = password;
    }

    /** @throws SeonSqlException HY024 for a console option other than true and false */
    public static boolean isEnabled(Map<String, String> options) {
        String enabled = setting(options, "console");
        if (enabled != null && !"true".equalsIgnoreCase(enabled) && !"false".equalsIgnoreCase(enabled)) {
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT, "console must be true or false: " + enabled);
        }
        return "true".equalsIgnoreCase(enabled);
    }

    /**
     * Reads URL options first, then {@code -Dseonsql.*}, then environment variables.
     * @return null while the console option is off (default)
     */
    public static ConsoleConfig resolve(Properties info, Map<String, String> options, String defaultName) {
        if (!isEnabled(options)) {
            return null;
        }
        String hostName = setting(options, "consoleHost");
        InetAddress host;
        try {
            host = hostName == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(hostName);
        } catch (UnknownHostException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT, "Unknown consoleHost: " + hostName, e);
        }

        int port = (int) number(setting(options, "consolePort"), "consolePort", DEFAULT_PORT, 65_535);
        String name = firstNonBlank(setting(options, "consoleName"), defaultName);

        String password = firstNonBlank(
                options.get("consolepassword"),
                info == null ? null : info.getProperty("consolePassword"),
                System.getProperty("seonsql.consolePassword"),
                System.getenv("SEONSQL_CONSOLE_PASSWORD")
        );
        if (!host.isLoopbackAddress()) {
            if (password == null) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                        "Non-loopback consoleHost requires consolePassword (or SEONSQL_CONSOLE_PASSWORD)");
            }
            if (password.length() < MIN_REMOTE_PASSWORD_LENGTH) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                        "consolePassword must have at least " + MIN_REMOTE_PASSWORD_LENGTH + " characters");
            }
        }
        return new ConsoleConfig(host, port, name, password == null ? null : password.toCharArray());
    }

    /** Only URL-explicit overrides for a database already exposed on the console. */
    public static ConsoleConfig ofUrl(Map<String, String> options) {
        String hostName = firstNonBlank(options.get("consolehost"));
        InetAddress host = null;
        try {
            host = hostName == null ? null : InetAddress.getByName(hostName);
        } catch (UnknownHostException ignored) {
        }
        String password = firstNonBlank(options.get("consolepassword"));
        return new ConsoleConfig(
                host,
                (int) number(options.get("consoleport"), "consolePort", -1, 65_535),
                firstNonBlank(options.get("consolename")),
                password == null ? null : password.toCharArray()
        );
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
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT,
                    name + " must be a number from 0 to " + max + ": " + text);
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

    public InetAddress host() {
        return host;
    }

    /** @return 0 for a random port, -1 when unset in {@link #ofUrl} */
    public int port() {
        return port;
    }

    public String name() {
        return name;
    }

    public char[] password() {
        return password;
    }
}

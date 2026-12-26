package com.seon.seonsql.jdbc;

import com.seon.seonsql.console.ConsoleConfig;
import com.seon.seonsql.console.SeonConsole;
import com.seon.seonsql.engine.DatabaseRegistry;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.net.RemoteSession;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.net.ServerConfig;
import com.seon.seonsql.security.LicensePayload;
import com.seon.seonsql.security.LicenseVerifier;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public final class SeonDriver implements Driver {
    public static final String URL_PREFIX = "jdbc:seonsql:";
    private static final String REMOTE_PREFIX = URL_PREFIX + "tcp://";
    private static final Pattern SECRET_OPTION = Pattern.compile("(?i);\\s*(?:key|password|serverpassword|consolepassword)\\s*=[^;]*");

    static {
        try {
            DriverManager.registerDriver(new SeonDriver());
        } catch (SQLException ignored) {
        }
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        return connect(url, info, DriverManager.getLoginTimeout());
    }

    /** @param loginTimeoutSeconds limit for a tcp:// login, 0 for the default of 10 seconds */
    Connection connect(String url, Properties info, int loginTimeoutSeconds) throws SQLException {
        if (!acceptsURL(url)) {
            return null;
        }
        if (url.startsWith(REMOTE_PREFIX)) {
            int semicolon = url.indexOf(';');
            String target = url.substring(REMOTE_PREFIX.length(), semicolon < 0 ? url.length() : semicolon);
            Map<String, String> options = parseOptions(url);
            String password = options.get("password");
            if (password == null && info != null) {
                password = info.getProperty("password");
            }
            return new SeonConnection(RemoteSession.connect(target, password, loginTimeoutSeconds), url,
                    isH2Mode(options));
        }
        ParsedUrl parsed = parseUrl(url);
        try {
            return DatabaseRegistry.connecting(parsed.canonicalKey, () -> {
                String defaultName = parsed.basePath == null ? parsed.canonicalKey.substring("mem:".length())
                        : String.valueOf(parsed.basePath.getFileName());
                boolean isServerOn = ServerConfig.isEnabled(parsed.options);
                // once the database is served its password source may be gone, and the application must still connect
                boolean isServed = isServerOn && SeonServer.isServing(parsed.canonicalKey);
                ServerConfig server = isServed ? ServerConfig.ofUrl(parsed.options)
                        : ServerConfig.resolve(info, parsed.options, defaultName);
                boolean isConsoleOn = ConsoleConfig.isEnabled(parsed.options);
                boolean isConsoled = isConsoleOn && SeonConsole.isServing(parsed.canonicalKey);
                ConsoleConfig console = isConsoled ? ConsoleConfig.ofUrl(parsed.options)
                        : ConsoleConfig.resolve(info, parsed.options, defaultName);
                LicensePayload license = LicenseVerifier.verifyDefault(LicenseVerifier.resolveKey(info, parsed.options));
                String initLocation = parsed.options.get("init");
                try {
                    SeonDatabase db = initLocation == null
                            ? DatabaseRegistry.getOrOpen(parsed.canonicalKey, parsed.basePath)
                            : DatabaseRegistry.getOrOpen(parsed.canonicalKey, parsed.basePath, initLocation,
                                    opened -> InitScript.apply(opened, initLocation, url));
                    if (isServerOn && !SeonServer.join(server, parsed.canonicalKey, license)) {
                        SeonServer.expose(isServed ? ServerConfig.resolve(info, parsed.options, defaultName) : server,
                                parsed.canonicalKey, parsed.basePath, license);
                    }
                    if (isConsoleOn && !SeonConsole.join(console, parsed.canonicalKey)) {
                        SeonConsole.expose(isConsoled ? ConsoleConfig.resolve(info, parsed.options, defaultName) : console,
                                parsed.canonicalKey, parsed.basePath);
                    }
                    return new SeonConnection(db, url, isH2Mode(parsed.options));
                } catch (RuntimeException | Error e) {
                    DatabaseRegistry.abandon(parsed.canonicalKey, e);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    /** URL without its license key and password options, for anything stored, returned or printed. */
    public static String redactUrl(String url) {
        return url == null ? null : SECRET_OPTION.matcher(url).replaceAll("");
    }

    @Override
    public boolean acceptsURL(String url) {
        return url != null && url.startsWith(URL_PREFIX);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
        return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
        return 3;
    }

    @Override
    public int getMinorVersion() {
        return 0;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    private static boolean isH2Mode(Map<String, String> options) {
        return "h2".equalsIgnoreCase(options.get("mode")) || "h2".equalsIgnoreCase(options.get("dialect"));
    }

    /** Options after the first semicolon, with lower-case names. */
    private static Map<String, String> parseOptions(String url) {
        Map<String, String> options = new HashMap<>();
        int semicolon = url.indexOf(';');
        if (semicolon >= 0) {
            for (String pair : url.substring(semicolon + 1).split(";")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    options.put(pair.substring(0, eq).trim().toLowerCase(Locale.ROOT), pair.substring(eq + 1).trim());
                }
            }
        }
        return options;
    }

    /** @throws SQLException 08001 for a foreign URL, an empty path and a tcp:// URL, which names no local database */
    public static ParsedUrl parseUrl(String url) throws SQLException {
        if (url == null || !url.startsWith(URL_PREFIX)) {
            throw SeonSqlException.toSQLException("Invalid SeonSQL JDBC URL: " + redactUrl(url), SqlState.UNABLE_TO_CONNECT);
        }
        if (url.startsWith(REMOTE_PREFIX)) {
            throw SeonSqlException.toSQLException("A tcp:// URL names a remote database: " + redactUrl(url),
                    SqlState.UNABLE_TO_CONNECT);
        }
        int semicolon = url.indexOf(';');
        String targetPart = url.substring(URL_PREFIX.length(), semicolon < 0 ? url.length() : semicolon);
        Map<String, String> options = parseOptions(url);

        if (targetPart.startsWith("mem:")) {
            String memName = targetPart.substring("mem:".length()).trim();
            if (memName.isEmpty()) {
                memName = "default";
            }
            return new ParsedUrl("mem:" + memName.toLowerCase(Locale.ROOT), null, options);
        }

        String pathStr = targetPart.startsWith("file:") ? targetPart.substring("file:".length()) : targetPart;
        pathStr = pathStr.trim();
        if (pathStr.isEmpty()) {
            throw SeonSqlException.toSQLException("Database path cannot be empty in URL: " + redactUrl(url),
                    SqlState.UNABLE_TO_CONNECT);
        }
        Path basePath = Path.of(pathStr).toAbsolutePath().normalize();
        return new ParsedUrl("file:" + basePath.toString(), basePath, options);
    }

    public record ParsedUrl(String canonicalKey, Path basePath, Map<String, String> options) {
    }
}

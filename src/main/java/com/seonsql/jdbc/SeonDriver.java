package com.seonsql.jdbc;

import com.seonsql.engine.DatabaseRegistry;
import com.seonsql.engine.SeonDatabase;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.security.LicenseVerifier;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public final class SeonDriver implements Driver {
    public static final String URL_PREFIX = "jdbc:seonsql:";
    private static final Pattern KEY_OPTION = Pattern.compile("(?i);\\s*key\\s*=[^;]*");

    static {
        try {
            DriverManager.registerDriver(new SeonDriver());
        } catch (SQLException ignored) {
        }
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) {
            return null;
        }
        ParsedUrl parsed = parseUrl(url);
        try {
            String licenseKey = LicenseVerifier.resolveKey(info, parsed.options);
            LicenseVerifier.verifyDefault(licenseKey);
            String initLocation = parsed.options.get("init");
            SeonDatabase db = initLocation == null
                    ? DatabaseRegistry.getOrOpen(parsed.canonicalKey, parsed.basePath)
                    : DatabaseRegistry.getOrOpen(parsed.canonicalKey, parsed.basePath, initLocation,
                            opened -> InitScript.apply(opened, initLocation, url));
            boolean h2Mode = "h2".equalsIgnoreCase(parsed.options.get("mode"))
                    || "h2".equalsIgnoreCase(parsed.options.get("dialect"));
            return new SeonConnection(db, url, h2Mode);
        } catch (RuntimeException e) {
            throw SeonSqlException.toSQLException(e);
        }
    }

    /** URL without its {@code ;key=} option, for anything stored, returned or printed. */
    public static String redactUrl(String url) {
        return url == null ? null : KEY_OPTION.matcher(url).replaceAll("");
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
        return 1;
    }

    @Override
    public int getMinorVersion() {
        return 1;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    public static ParsedUrl parseUrl(String url) throws SQLException {
        if (url == null || !url.startsWith(URL_PREFIX)) {
            throw SeonSqlException.toSQLException("Invalid SeonSQL JDBC URL: " + redactUrl(url), SqlState.UNABLE_TO_CONNECT);
        }
        String remainder = url.substring(URL_PREFIX.length());
        String targetPart = remainder;
        Map<String, String> options = new HashMap<>();

        int semiIdx = remainder.indexOf(';');
        if (semiIdx >= 0) {
            targetPart = remainder.substring(0, semiIdx);
            String optPart = remainder.substring(semiIdx + 1);
            for (String pair : optPart.split(";")) {
                if (pair.isBlank()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    options.put(pair.substring(0, eq).trim().toLowerCase(), pair.substring(eq + 1).trim());
                }
            }
        }

        if (targetPart.startsWith("mem:")) {
            String memName = targetPart.substring("mem:".length()).trim();
            if (memName.isEmpty()) {
                memName = "default";
            }
            return new ParsedUrl("mem:" + memName.toLowerCase(), null, options);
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

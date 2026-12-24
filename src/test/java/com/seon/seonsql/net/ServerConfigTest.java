package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerConfigTest {
    private static final List<String> PROPERTIES =
            List.of("seonsql.server", "seonsql.serverPassword", "seonsql.serverPasswordFile", "seonsql.serverPort");
    private static final String PASSWORD = "twelve-chars";

    @AfterEach
    void clearProperties() {
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    @DisplayName("The server is off by default and a URL option beats the system property")
    void offByDefault() {
        // when
        ServerConfig byDefault = ServerConfig.resolve(new Properties(), Map.of(), "db");
        System.setProperty("seonsql.server", "true");
        ServerConfig switchedOff = ServerConfig.resolve(new Properties(), Map.of("server", "false"), "db");
        SeonSqlException switchedOn = assertThrows(SeonSqlException.class,
                () -> ServerConfig.resolve(new Properties(), Map.of(), "db"));

        // then
        assertNull(byDefault);
        assertNull(switchedOff);
        assertEquals(SqlState.INVALID_AUTHORIZATION, switchedOn.getSqlState());
    }

    @Test
    @DisplayName("server=true without a password fails the connection with 28000 and starts nothing")
    void passwordIsRequired() {
        // given
        String url = TestDb.uniqueMemUrl() + ";server=true;serverPort=0";

        // when
        SQLException refused = assertThrows(SQLInvalidAuthorizationSpecException.class, () -> TestDb.connect(url));

        // then
        assertEquals("28000", refused.getSQLState());
        assertTrue(refused.getMessage().contains("SEONSQL_SERVER_PASSWORD"));
        assertEquals(-1, SeonServer.port());
    }

    @Test
    @DisplayName("Password sources are read in the order URL, connection property, system property, file")
    void passwordPrecedence(@TempDir Path dir) throws Exception {
        // given
        Path file = Files.writeString(dir.resolve("pw"), "password-from-file\n");
        Properties info = new Properties();
        info.setProperty("serverPassword", "password-from-property");
        System.setProperty("seonsql.serverPassword", "password-from-system");
        System.setProperty("seonsql.serverPasswordFile", file.toString());

        // when
        ServerConfig url = ServerConfig.resolve(info, Map.of("server", "true", "serverpassword", "password-from-url"), "db");
        ServerConfig property = ServerConfig.resolve(info, Map.of("server", "true"), "db");
        ServerConfig system = ServerConfig.resolve(null, Map.of("server", "true"), "db");
        System.clearProperty("seonsql.serverPassword");
        ServerConfig fromFile = ServerConfig.resolve(null, Map.of("server", "true"), "db");

        // then
        assertArrayEquals("password-from-url".toCharArray(), url.password());
        assertArrayEquals("password-from-property".toCharArray(), property.password());
        assertArrayEquals("password-from-system".toCharArray(), system.password());
        assertArrayEquals("password-from-file".toCharArray(), fromFile.password());
    }

    @Test
    @DisplayName("An unreadable password file is 28000 and does not reveal its path")
    void unreadablePasswordFile(@TempDir Path dir) {
        // given
        System.setProperty("seonsql.serverPasswordFile", dir.resolve("missing-file").toString());

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class,
                () -> ServerConfig.resolve(null, Map.of("server", "true"), "db"));

        // then
        assertEquals(SqlState.INVALID_AUTHORIZATION, refused.getSqlState());
        assertFalse(refused.getMessage().contains("missing-file"));
        assertNull(refused.getCause());
    }

    @Test
    @DisplayName("Defaults are loopback, port 17432, the database name and a 300 second idle limit")
    void defaults() {
        // when
        ServerConfig config = ServerConfig.resolve(null, Map.of("server", "true", "serverpassword", PASSWORD), "db");

        // then
        assertEquals(InetAddress.getLoopbackAddress(), config.host());
        assertEquals(17432, config.port());
        assertEquals("db", config.name());
        assertEquals(300_000, config.idleTxTimeoutMs());
    }

    @Test
    @DisplayName("Other settings come from the URL first and from -Dseonsql.* second")
    void settingPrecedence() {
        // given
        System.setProperty("seonsql.serverPort", "1111");

        // when
        ServerConfig url = ServerConfig.resolve(null,
                Map.of("server", "true", "serverpassword", PASSWORD, "serverport", "2222", "servername", "Zest"), "db");
        ServerConfig system = ServerConfig.resolve(null, Map.of("server", "true", "serverpassword", PASSWORD), "db");

        // then
        assertEquals(2222, url.port());
        assertEquals("Zest", url.name());
        assertEquals(1111, system.port());
    }

    @ParameterizedTest
    @CsvSource({"server, yes", "serverport, 65536", "serverport, -1", "serverport, abc", "serveridletxtimeoutms, -5"})
    @DisplayName("A malformed setting is HY024 instead of a silent default")
    void malformedSetting(String option, String value) {
        // given
        Map<String, String> options = new HashMap<>(Map.of("server", "true", "serverpassword", PASSWORD));
        options.put(option, value);

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> ServerConfig.resolve(null, options, "db"));

        // then
        assertEquals(SqlState.INVALID_ARGUMENT, refused.getSqlState());
    }

    @Test
    @DisplayName("A password under 12 characters is refused wherever it comes from, without repeating it")
    void shortPassword() {
        // given
        Map<String, String> url = Map.of("server", "true", "serverpassword", "eleven-char");
        System.setProperty("seonsql.serverPassword", "short");

        for (Map<String, String> options : List.of(url, Map.of("server", "true"))) {
            // when
            SeonSqlException refused = assertThrows(SeonSqlException.class,
                    () -> ServerConfig.resolve(null, options, "db"));

            // then
            assertEquals(SqlState.INVALID_AUTHORIZATION, refused.getSqlState());
            assertTrue(refused.getMessage().contains("at least 12 characters"), refused.getMessage());
            assertFalse(refused.getMessage().contains("eleven-char"));
        }
    }

    @Test
    @DisplayName("Option names are read the same way in a locale with other case rules")
    void optionNamesInTurkish() throws SQLException {
        // given
        Locale here = Locale.getDefault();
        Locale.setDefault(Locale.of("tr", "TR"));
        try {
            // when
            SeonDriver.ParsedUrl parsed = SeonDriver.parseUrl("jdbc:seonsql:mem:ZIP;serverIdleTxTimeoutMs=5;INIT=x;PASSWORD=p");

            // then
            assertEquals("mem:zip", parsed.canonicalKey());
            assertEquals(Map.of("serveridletxtimeoutms", "5", "init", "x", "password", "p"), parsed.options());
        } finally {
            Locale.setDefault(here);
        }
    }

    @Test
    @DisplayName("toString never shows the password")
    void toStringHidesPassword() {
        // when
        String text = ServerConfig.resolve(null, Map.of("server", "true", "serverpassword", "hunter2-hunter2"), "db").toString();

        // then
        assertFalse(text.contains("hunter2-hunter2"));
        assertTrue(text.contains("port=17432"));
    }

    @Test
    @DisplayName("The license key and both passwords are cut from every URL shown to the outside")
    void urlIsRedacted() throws SQLException {
        // given
        String url = TestDb.uniqueMemUrl();
        String secrets = ";KEY=" + TestDb.license() + "; Password =p1;server=true;serverPassword=p2-p2-p2-p2-p2;serverPort=0;mode=h2";

        // when
        String shown;
        try (Connection conn = TestDb.connect(url + secrets)) {
            shown = conn.getMetaData().getURL();
        } finally {
            TestDb.closeDatabase(url);
        }

        // then
        assertEquals(url + ";server=true;serverPort=0;mode=h2", shown);
        assertEquals(shown, SeonDriver.redactUrl(url + secrets));
    }
}

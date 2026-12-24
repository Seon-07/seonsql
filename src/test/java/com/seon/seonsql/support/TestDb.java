package com.seon.seonsql.support;

import com.seon.seonsql.engine.DatabaseRegistry;
import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.security.TestLicenseKeys;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** 테스트 전용 라이선스로 SeonSQL 연결을 여는 헬퍼. */
public final class TestDb {
    private static final String LICENSE = loadLicense();

    static {
        TestLicenseKeys.install();
    }

    private TestDb() {
    }

    public static String license() {
        return LICENSE;
    }

    /** 테스트마다 다른 이름의 인메모리 DB URL. 같은 이름은 DatabaseRegistry 에서 공유된다. */
    public static String uniqueMemUrl() {
        return "jdbc:seonsql:mem:t_" + UUID.randomUUID().toString().replace("-", "");
    }

    public static String fileUrl(Path dir, String name) {
        return "jdbc:seonsql:file:" + dir.resolve(name).toAbsolutePath();
    }

    public static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, "test", LICENSE);
    }

    /** Connection.close 는 DB 를 닫지 않으므로 레지스트리에서 직접 닫아 파일 핸들과 메모리를 반환한다. */
    public static void closeDatabase(String url) throws SQLException {
        DatabaseRegistry.closeAndRemove(SeonDriver.parseUrl(url).canonicalKey());
    }

    private static String loadLicense() {
        try (InputStream is = TestDb.class.getResourceAsStream("/test-license.txt")) {
            if (is == null) {
                throw new IllegalStateException("test-license.txt not found on test classpath");
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

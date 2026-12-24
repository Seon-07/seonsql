package com.seon.seonsql.security;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LicenseVerifierTest {
    private static final LocalDate ISSUED = LocalDate.of(2026, 1, 1);
    private static final LocalDate EXPIRES = LocalDate.of(2026, 12, 31);
    private static final String CLASS_ENTRY = "com/seon/seonsql/security/LicenseVerifier.class";

    private static KeyPair keys;

    @BeforeAll
    static void generateKeys() throws Exception {
        keys = LicenseIssuer.generateKeyPair();
    }

    @Test
    @DisplayName("유효한 키는 subject, 만료일, 발급일을 돌려준다")
    void valid() throws Exception {
        String token = LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED);

        LicensePayload payload = LicenseVerifier.verify(token, keys.getPublic(), LocalDate.of(2026, 6, 1));

        assertEquals("acme", payload.subject());
        assertEquals(EXPIRES, payload.expiresAt());
        assertEquals(ISSUED, payload.issuedAt());
        assertTrue(token.startsWith(LicenseVerifier.PREFIX + "."));
    }

    @Test
    @DisplayName("만료일 당일까지는 유효하고 앞뒤 공백은 무시한다")
    void validOnExpiryDay() throws Exception {
        String token = LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED);

        LicensePayload payload = LicenseVerifier.verify("  " + token + "\n", keys.getPublic(), EXPIRES);

        assertEquals("acme", payload.subject());
    }

    @Test
    @DisplayName("만료일이 NEVER 면 expiresAt 은 null 이고 만료되지 않는다")
    void neverExpires() throws Exception {
        String token = LicenseIssuer.issue(keys.getPrivate(), "forever", null, ISSUED);

        LicensePayload payload = LicenseVerifier.verify(token, keys.getPublic(), LocalDate.of(2999, 1, 1));

        assertNull(payload.expiresAt());
    }

    @Test
    @DisplayName("만료일 다음 날에는 expired 로 거부한다")
    void expired() throws Exception {
        String token = LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED);

        SeonSqlException ex = assertRejected(token, EXPIRES.plusDays(1));

        assertTrue(ex.getMessage().contains("expired"), ex.getMessage());
    }

    @Test
    @DisplayName("서명의 S 부분을 바꾸면 서명 검증에 실패한다")
    void tamperedSignatureScalar() throws Exception {
        String tampered = flipSignatureByte(LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED), 32);

        SeonSqlException ex = assertRejected(tampered, ISSUED);

        assertEquals("Invalid SeonSQL license signature", ex.getMessage());
    }

    @Test
    @DisplayName("서명의 R 부분을 바꿔도 거부한다")
    void tamperedSignaturePoint() throws Exception {
        String tampered = flipSignatureByte(LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED), 0);

        // R 이 유효한 점으로 디코딩되지 않으면 JDK 가 SignatureException 을 던져 메시지가 달라진다
        assertRejected(tampered, ISSUED);
    }

    @Test
    @DisplayName("payload 를 바꾸고 원래 서명을 붙이면 서명 검증에 실패한다")
    void tamperedPayload() throws Exception {
        String token = LicenseIssuer.issue(keys.getPrivate(), "acme", EXPIRES, ISSUED);
        String[] parts = token.split("\\.");
        String forged = "sub=acme|exp=NEVER|iat=" + ISSUED;
        String forgedPart = Base64.getUrlEncoder().withoutPadding().encodeToString(forged.getBytes(StandardCharsets.UTF_8));

        SeonSqlException ex = assertRejected(parts[0] + "." + forgedPart + "." + parts[2], ISSUED);

        assertEquals("Invalid SeonSQL license signature", ex.getMessage());
    }

    @Test
    @DisplayName("다른 키로 서명한 라이선스는 거부한다")
    void signedByOtherKey() throws Exception {
        KeyPair other = LicenseIssuer.generateKeyPair();
        String token = LicenseIssuer.issue(other.getPrivate(), "acme", EXPIRES, ISSUED);

        SeonSqlException ex = assertRejected(token, ISSUED);

        assertEquals("Invalid SeonSQL license signature", ex.getMessage());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("키가 없거나 공백이면 required 로 거부한다")
    void missing(String token) {
        SeonSqlException ex = assertRejected(token, ISSUED);

        assertEquals("SeonSQL license key is required", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "SEON1.onlytwo", "SEON2.abc.def", "SEON1.a.b.c"})
    @DisplayName("형식이 깨진 키는 Malformed 로 거부한다")
    void malformed(String token) {
        SeonSqlException ex = assertRejected(token, ISSUED);

        assertEquals("Malformed SeonSQL license key", ex.getMessage());
    }

    @Test
    @DisplayName("Base64URL 이 아닌 문자가 들어 있으면 encoding 오류로 거부한다")
    void invalidEncoding() {
        SeonSqlException ex = assertRejected("SEON1.!!!.@@@", ISSUED);

        assertEquals("Invalid license key encoding", ex.getMessage());
    }

    @Test
    @DisplayName("테스트 seam 으로 설치한 공개키로 test-license.txt 가 검증된다")
    void testLicenseVerifiesWithClasspathKey() {
        LicensePayload payload = LicenseVerifier.verifyDefault(TestDb.license());

        assertEquals("seonsql-test", payload.subject());
        assertNull(payload.expiresAt());
    }

    @Test
    @DisplayName("L-3 기본 공개키는 클래스패스에서 섀도잉된 키가 아니라 LicenseVerifier 코드 소스의 키다")
    void defaultKeyIgnoresClasspathShadow() throws Exception {
        URL shadow = LicenseVerifier.class.getResource(LicenseVerifier.PUBLIC_KEY_RESOURCE);
        assertTrue(shadow.getPath().contains("/test"), shadow.toString());
        PublicKey own = LicenseVerifier.decodePublicKey(LicenseVerifier.readOwnPublicKey());
        assertNotEquals(TestLicenseKeys.testKey(), own);

        String license = TestDb.license();
        LicenseVerifier.useTestPublicKey(null);
        try {
            assertEquals(own, LicenseVerifier.loadDefaultPublicKey());
            assertThrows(SeonSqlException.class, () -> LicenseVerifier.verifyDefault(license));
        } finally {
            TestLicenseKeys.install();
        }
    }

    @Test
    @DisplayName("H-3 일반 jar: 앞선 jar 의 섀도 키가 아니라 LicenseVerifier 가 든 jar 의 키를 읽고, 없으면 거부한다")
    void ownKeyFromPlainJar(@TempDir Path dir) throws Exception {
        URL shadow = writeJar(dir.resolve("shadow.jar"), Map.of("seonsql-public.key", "SHADOW")).toUri().toURL();
        URL driver = writeJar(dir.resolve("driver.jar"), Map.of(CLASS_ENTRY, "x", "seonsql-public.key", "OWN"))
                .toUri().toURL();
        URL keyless = writeJar(dir.resolve("keyless.jar"), Map.of(CLASS_ENTRY, "x")).toUri().toURL();

        try (URLClassLoader loader = new URLClassLoader(new URL[]{shadow, driver}, null)) {
            byte[] key = LicenseVerifier.readOwnPublicKey(loader.getResource(CLASS_ENTRY), loader);
            assertEquals("OWN", new String(key, StandardCharsets.UTF_8));
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[]{shadow, keyless}, null)) {
            URL classUrl = loader.getResource(CLASS_ENTRY);
            SeonSqlException ex = assertThrows(SeonSqlException.class, () -> LicenseVerifier.readOwnPublicKey(classUrl, loader));
            assertEquals(SqlState.INVALID_AUTHORIZATION, ex.getSqlState());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jar:nested:/srv/app.jar/!BOOT-INF/lib/", "jar:file:/srv/app.jar!/BOOT-INF/lib/"})
    @DisplayName("H-3 Spring Boot 중첩 jar URL 에서도 같은 jar 의 키만 읽는다")
    void ownKeyFromNestedJar(String bootLib) throws Exception {
        String own = bootLib + "seonsql.jar!/";
        String other = bootLib + "evil.jar!/";
        InMemoryUrls urls = new InMemoryUrls(Map.of(
                own + CLASS_ENTRY, "x",
                own + "seonsql-public.key", "OWN",
                other + "seonsql-public.key", "SHADOW"));
        URL classUrl = urls.url(own + CLASS_ENTRY);

        byte[] key = LicenseVerifier.readOwnPublicKey(classUrl,
                urls.loader(other + "seonsql-public.key", own + "seonsql-public.key"));

        assertEquals("OWN", new String(key, StandardCharsets.UTF_8));
        SeonSqlException ex = assertThrows(SeonSqlException.class,
                () -> LicenseVerifier.readOwnPublicKey(classUrl, urls.loader(other + "seonsql-public.key")));
        assertEquals(SqlState.INVALID_AUTHORIZATION, ex.getSqlState());
    }

    @Test
    @DisplayName("CR5-7 IntelliJ (out/production/classes + resources, per-module dir) and Gradle outputs read only their own key")
    void ownKeyFromDevOutputDirs(@TempDir Path dir) throws Exception {
        Path shadow = writeDir(dir.resolve("shadow"), Map.of("seonsql-public.key", "SHADOW"));
        String[][] layouts = {
                {"out/production/classes", "out/production/resources"},
                {"build/classes/java/main", "build/resources/main"},
                {"out/production/seonsql", "out/production/seonsql"}};
        for (String[] layout : layouts) {
            Path classes = writeDir(dir.resolve(layout[0]), Map.of(CLASS_ENTRY, "x"));
            Path resources = writeDir(dir.resolve(layout[1]), Map.of("seonsql-public.key", "OWN"));
            URL[] path = {shadow.toUri().toURL(), classes.toUri().toURL(), resources.toUri().toURL()};
            try (URLClassLoader loader = new URLClassLoader(path, null)) {
                byte[] key = LicenseVerifier.readOwnPublicKey(loader.getResource(CLASS_ENTRY), loader);
                assertEquals("OWN", new String(key, StandardCharsets.UTF_8), layout[0]);
            }
        }
        Path loneClasses = writeDir(dir.resolve("other/out/production/classes"), Map.of(CLASS_ENTRY, "x"));
        Path elsewhere = writeDir(dir.resolve("evil/out/production/resources"), Map.of("seonsql-public.key", "EVIL"));
        URL[] attack = {shadow.toUri().toURL(), elsewhere.toUri().toURL(), loneClasses.toUri().toURL()};
        try (URLClassLoader loader = new URLClassLoader(attack, null)) {
            URL classUrl = loader.getResource(CLASS_ENTRY);
            SeonSqlException ex = assertThrows(SeonSqlException.class, () -> LicenseVerifier.readOwnPublicKey(classUrl, loader));
            assertEquals(SqlState.INVALID_AUTHORIZATION, ex.getSqlState());
        }
    }

    @Test
    @DisplayName("SM-1 키 파일을 못 읽으면 경로와 cause 없이 28000")
    void keyFileErrorHidesPath(@TempDir Path dir) {
        assumeTrue(System.getProperty(LicenseVerifier.SYS_PROP_KEY) == null);
        String missing = dir.resolve("secret-dir").resolve("missing.key").toString();
        String previous = System.setProperty(LicenseVerifier.SYS_PROP_KEY_FILE, missing);
        try {
            SeonSqlException ex = assertThrows(SeonSqlException.class,
                    () -> LicenseVerifier.resolveKey(new Properties(), Map.of()));
            assertEquals(SqlState.INVALID_AUTHORIZATION, ex.getSqlState());
            assertFalse(ex.getMessage().contains("secret-dir"), ex.getMessage());
            assertNull(ex.getCause());
        } finally {
            if (previous == null) {
                System.clearProperty(LicenseVerifier.SYS_PROP_KEY_FILE);
            } else {
                System.setProperty(LicenseVerifier.SYS_PROP_KEY_FILE, previous);
            }
        }
    }

    @Test
    @DisplayName("L-1 명시 키가 비밀번호보다 먼저이고, SEON1 로 시작하지 않는 비밀번호는 키가 아니다")
    void keyResolutionOrder() {
        assumeTrue(System.getenv(LicenseVerifier.ENV_KEY) == null && System.getenv(LicenseVerifier.ENV_KEY_FILE) == null);
        Properties props = new Properties();
        props.setProperty("password", "sa");
        assertNull(LicenseVerifier.resolveKey(props, Map.of()));

        props.setProperty("password", "SEON1.from.password");
        assertEquals("SEON1.from.password", LicenseVerifier.resolveKey(props, Map.of()));
        assertEquals("SEON1.from.url", LicenseVerifier.resolveKey(props, Map.of("key", "SEON1.from.url")));

        String previous = System.setProperty(LicenseVerifier.SYS_PROP_KEY, "SEON1.from.sysprop");
        try {
            assertEquals("SEON1.from.sysprop", LicenseVerifier.resolveKey(props, Map.of()));
        } finally {
            if (previous == null) {
                System.clearProperty(LicenseVerifier.SYS_PROP_KEY);
            } else {
                System.setProperty(LicenseVerifier.SYS_PROP_KEY, previous);
            }
        }
    }

    private static Path writeJar(Path file, Map<String, String> entries) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                out.putNextEntry(new JarEntry(e.getKey()));
                out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return file;
    }

    private static Path writeDir(Path root, Map<String, String> entries) throws IOException {
        for (Map.Entry<String, String> e : entries.entrySet()) {
            Path file = root.resolve(e.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue());
        }
        return root;
    }

    /** URLs served from memory, standing in for protocols the JDK cannot open (jar:nested:, jar-in-jar). */
    private static final class InMemoryUrls extends URLStreamHandler {
        private final Map<String, String> content;

        InMemoryUrls(Map<String, String> content) {
            this.content = content;
        }

        URL url(String spec) throws IOException {
            return URL.of(URI.create(spec), this);
        }

        ClassLoader loader(String... keyUrls) {
            return new ClassLoader(null) {
                @Override
                public Enumeration<URL> getResources(String name) throws IOException {
                    List<URL> found = new ArrayList<>();
                    for (String spec : keyUrls) {
                        if (spec.endsWith("/" + name)) {
                            found.add(url(spec));
                        }
                    }
                    return Collections.enumeration(found);
                }
            };
        }

        @Override
        protected URLConnection openConnection(URL u) throws IOException {
            String data = content.get(u.toExternalForm());
            if (data == null) {
                throw new FileNotFoundException(u.toExternalForm());
            }
            return new URLConnection(u) {
                @Override
                public void connect() {
                }

                @Override
                public InputStream getInputStream() {
                    return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
                }
            };
        }
    }

    private static String flipSignatureByte(String token, int index) {
        String[] parts = token.split("\\.");
        byte[] sig = Base64.getUrlDecoder().decode(parts[2]);
        sig[index] ^= 0x01;
        return parts[0] + "." + parts[1] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
    }

    private static SeonSqlException assertRejected(String token, LocalDate today) {
        SeonSqlException ex = assertThrows(SeonSqlException.class,
                () -> LicenseVerifier.verify(token, keys.getPublic(), today));
        assertEquals(SqlState.INVALID_AUTHORIZATION, ex.getSqlState());
        return ex;
    }
}

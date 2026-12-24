package com.seon.seonsql.security;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;

public final class LicenseVerifier {
    public static final String PREFIX = "SEON1";
    public static final String PUBLIC_KEY_RESOURCE = "/seonsql-public.key";
    public static final String SYS_PROP_KEY = "seonsql.key";
    public static final String SYS_PROP_KEY_FILE = "seonsql.keyFile";
    public static final String ENV_KEY = "SEONSQL_KEY";
    public static final String ENV_KEY_FILE = "SEONSQL_KEY_FILE";

    private static volatile PublicKey cachedDefaultPublicKey;
    private static volatile PublicKey testPublicKey;

    private LicenseVerifier() {
    }

    public static LicensePayload verifyDefault(String licenseKey) {
        return verify(licenseKey, loadDefaultPublicKey(), LocalDate.now());
    }

    public static LicensePayload verify(String licenseKey, PublicKey publicKey, LocalDate today) {
        if (licenseKey == null || licenseKey.isBlank()) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "SeonSQL license key is required");
        }
        String trimmed = licenseKey.trim();
        String[] parts = trimmed.split("\\.");
        if (parts.length != 3 || !PREFIX.equals(parts[0])) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Malformed SeonSQL license key");
        }

        byte[] payloadBytes;
        byte[] sigBytes;
        try {
            payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            sigBytes = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Invalid license key encoding", e);
        }

        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(payloadBytes);
            if (!verifier.verify(sigBytes)) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Invalid SeonSQL license signature");
            }
        } catch (SeonSqlException e) {
            throw e;
        } catch (Exception e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "License verification failed", e);
        }

        LicensePayload payload = parsePayload(new String(payloadBytes, StandardCharsets.UTF_8));
        if (payload.isExpired(today)) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "SeonSQL license expired on " + payload.expiresAt());
        }
        return payload;
    }

    /**
     * Explicit sources first: URL {@code ;key=}, property {@code key}, system property, environment.
     * @implNote the password counts only when it starts with SEON1, so a pool default such as "sa" is ignored
     */
    public static String resolveKey(Properties jdbcProps, Map<String, String> urlOptions) {
        String urlKey = urlOptions == null ? null : urlOptions.get("key");
        if (urlKey != null && !urlKey.isBlank()) {
            return urlKey.trim();
        }
        String propKey = jdbcProps == null ? null : jdbcProps.getProperty("key");
        if (propKey != null && !propKey.isBlank()) {
            return propKey.trim();
        }
        String sysKey = System.getProperty(SYS_PROP_KEY);
        if (sysKey != null && !sysKey.isBlank()) {
            return sysKey.trim();
        }
        String sysKeyFile = System.getProperty(SYS_PROP_KEY_FILE);
        if (sysKeyFile != null && !sysKeyFile.isBlank()) {
            return readKeyFile(sysKeyFile);
        }
        String envKey = System.getenv(ENV_KEY);
        if (envKey != null && !envKey.isBlank()) {
            return envKey.trim();
        }
        String envKeyFile = System.getenv(ENV_KEY_FILE);
        if (envKeyFile != null && !envKeyFile.isBlank()) {
            return readKeyFile(envKeyFile);
        }
        String pwd = jdbcProps == null ? null : jdbcProps.getProperty("password");
        if (pwd != null && pwd.trim().startsWith(PREFIX)) {
            return pwd.trim();
        }
        return null;
    }

    public static PublicKey loadDefaultPublicKey() {
        PublicKey override = testPublicKey;
        if (override != null) {
            return override;
        }
        PublicKey key = cachedDefaultPublicKey;
        if (key != null) {
            return key;
        }
        try {
            PublicKey loaded = decodePublicKey(readOwnPublicKey());
            cachedDefaultPublicKey = loaded;
            return loaded;
        } catch (SeonSqlException e) {
            throw e;
        } catch (Exception e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Failed to load embedded public key", e);
        }
    }

    /** Test seam; null restores the embedded key. The package is sealed in the jar so other jars cannot call it. */
    static void useTestPublicKey(PublicKey key) {
        testPublicKey = key;
    }

    static byte[] readOwnPublicKey() throws IOException {
        ClassLoader loader = LicenseVerifier.class.getClassLoader();
        return readOwnPublicKey(LicenseVerifier.class.getResource("LicenseVerifier.class"),
                loader == null ? ClassLoader.getSystemClassLoader() : loader);
    }

    /**
     * Reads only the key whose URL shares this class's base (same jar or directory).
     * @implNote compares URL text, so nested jars work; dev output dirs (Gradle, IntelliJ) add their resources dir
     */
    static byte[] readOwnPublicKey(URL classUrl, ClassLoader loader) throws IOException {
        String entryName = PUBLIC_KEY_RESOURCE.substring(1);
        String classForm = classUrl == null ? "" : classUrl.toExternalForm();
        String classEntry = LicenseVerifier.class.getName().replace('.', '/') + ".class";
        if (!classForm.endsWith(classEntry)) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Embedded public key not found");
        }
        String base = classForm.substring(0, classForm.length() - classEntry.length());
        String ownKey = base + entryName;
        String devKey = null;
        if ("file".equals(classUrl.getProtocol()) && base.endsWith("/classes/java/main/")) {
            devKey = base.substring(0, base.length() - "classes/java/main/".length()) + "resources/main/" + entryName;
        } else if ("file".equals(classUrl.getProtocol()) && base.endsWith("/out/production/classes/")) {
            devKey = base.substring(0, base.length() - "classes/".length()) + "resources/" + entryName;
        }
        URL fallback = null;
        for (URL candidate : Collections.list(loader.getResources(entryName))) {
            String form = candidate.toExternalForm();
            if (form.equals(ownKey)) {
                return readUrl(candidate);
            }
            if (form.equals(devKey)) {
                fallback = candidate;
            }
        }
        if (fallback == null) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Embedded public key not found");
        }
        return readUrl(fallback);
    }

    private static byte[] readUrl(URL url) throws IOException {
        URLConnection connection = url.openConnection();
        // an uncached jar connection closes its JarFile with the stream
        connection.setUseCaches(false);
        try (InputStream is = connection.getInputStream()) {
            return is.readAllBytes();
        }
    }

    /** @param encoded Base64 X.509 text as written by LicenseIssuer keygen */
    static PublicKey decodePublicKey(byte[] encoded) throws Exception {
        String b64 = new String(encoded, StandardCharsets.UTF_8).replaceAll("\\s+", "");
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(b64)));
    }

    /** @throws SeonSqlException 28000 naming only the failure type; the path and cause stay out of logs */
    private static String readKeyFile(String pathStr) {
        try {
            return Files.readString(Path.of(pathStr), StandardCharsets.UTF_8).trim();
        } catch (IOException | RuntimeException e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                    "Failed to read license key file (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static LicensePayload parsePayload(String text) {
        String subject = null;
        LocalDate expiresAt = null;
        LocalDate issuedAt = null;
        for (String pair : text.split("\\|")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = pair.substring(0, eq).trim();
            String v = pair.substring(eq + 1).trim();
            switch (k) {
                case "sub" -> subject = v;
                case "exp" -> expiresAt = "NEVER".equalsIgnoreCase(v) ? null : LocalDate.parse(v);
                case "iat" -> issuedAt = LocalDate.parse(v);
                default -> {
                }
            }
        }
        if (subject == null || subject.isBlank() || issuedAt == null) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Invalid license payload structure");
        }
        return new LicensePayload(subject, expiresAt, issuedAt);
    }
}

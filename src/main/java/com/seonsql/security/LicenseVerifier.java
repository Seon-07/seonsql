package com.seonsql.security;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.LocalDate;
import java.util.Base64;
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

    public static String resolveKey(Properties jdbcProps, Map<String, String> urlOptions) {
        if (urlOptions != null) {
            String urlKey = urlOptions.get("key");
            if (urlKey != null && !urlKey.isBlank()) {
                return urlKey.trim();
            }
        }
        if (jdbcProps != null) {
            String propKey = jdbcProps.getProperty("key");
            if (propKey != null && !propKey.isBlank()) {
                return propKey.trim();
            }
            String pwd = jdbcProps.getProperty("password");
            if (pwd != null && !pwd.isBlank()) {
                return pwd.trim();
            }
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
        return null;
    }

    public static PublicKey loadDefaultPublicKey() {
        PublicKey key = cachedDefaultPublicKey;
        if (key != null) {
            return key;
        }
        try (InputStream is = LicenseVerifier.class.getResourceAsStream(PUBLIC_KEY_RESOURCE)) {
            if (is == null) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Embedded public key not found");
            }
            String b64 = new String(is.readAllBytes(), StandardCharsets.UTF_8).replaceAll("\\s+", "");
            byte[] encoded = Base64.getDecoder().decode(b64);
            KeyFactory kf = KeyFactory.getInstance("Ed25519");
            PublicKey loaded = kf.generatePublic(new X509EncodedKeySpec(encoded));
            cachedDefaultPublicKey = loaded;
            return loaded;
        } catch (SeonSqlException e) {
            throw e;
        } catch (Exception e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Failed to load embedded public key", e);
        }
    }

    private static String readKeyFile(String pathStr) {
        try {
            return Files.readString(Path.of(pathStr), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "Failed to read license key file: " + pathStr, e);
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

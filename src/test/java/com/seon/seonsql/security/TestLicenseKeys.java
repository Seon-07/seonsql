package com.seon.seonsql.security;

import java.io.InputStream;
import java.security.PublicKey;

/** Installs the test public key (src/test/resources) through the LicenseVerifier test seam. */
public final class TestLicenseKeys {
    private static final PublicKey TEST_KEY = load();

    private TestLicenseKeys() {
    }

    public static void install() {
        LicenseVerifier.useTestPublicKey(TEST_KEY);
    }

    public static PublicKey testKey() {
        return TEST_KEY;
    }

    private static PublicKey load() {
        try (InputStream is = TestLicenseKeys.class.getResourceAsStream(LicenseVerifier.PUBLIC_KEY_RESOURCE)) {
            if (is == null) {
                throw new IllegalStateException("seonsql-public.key not found on test classpath");
            }
            return LicenseVerifier.decodePublicKey(is.readAllBytes());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load test public key", e);
        }
    }
}

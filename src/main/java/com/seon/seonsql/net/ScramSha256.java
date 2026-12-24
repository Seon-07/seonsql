package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Mutual password proof with the SCRAM-SHA-256 computations of RFC 5802 and RFC 7677. */
final class ScramSha256 {
    static final int SALT_BYTES = 16;
    static final int NONCE_BYTES = 24;
    static final int KEY_BYTES = 32;
    static final int ITERATIONS = 100_000;
    static final int MIN_ITERATIONS = 10_000;
    static final int MAX_ITERATIONS = 1_000_000;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] clientKey;
    private final byte[] storedKey;
    private final byte[] serverKey;

    private ScramSha256(byte[] clientKey, byte[] storedKey, byte[] serverKey) {
        this.clientKey = clientKey;
        this.storedKey = storedKey;
        this.serverKey = serverKey;
    }

    static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /** Server side; keeps neither the password nor the client key. */
    static ScramSha256 forServer(char[] password, byte[] salt, int iterations) {
        ScramSha256 keys = derive(password, salt, iterations);
        return new ScramSha256(null, keys.storedKey, keys.serverKey);
    }

    /**
     * Client side, with the salt and the iteration count a server sent.
     * @throws SeonSqlException 08P01 outside 10,000 to 1,000,000 iterations, before any derivation
     */
    static ScramSha256 forClient(char[] password, byte[] salt, int iterations) {
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Server asked for " + iterations + " password iterations");
        }
        return derive(password, salt, iterations);
    }

    static ScramSha256 derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BYTES * 8);
        try {
            byte[] saltedPassword = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            byte[] clientKey = hmac(saltedPassword, "Client Key".getBytes(StandardCharsets.US_ASCII));
            byte[] serverKey = hmac(saltedPassword, "Server Key".getBytes(StandardCharsets.US_ASCII));
            return new ScramSha256(clientKey, sha256(clientKey), serverKey);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SCRAM-SHA-256 is not available in this JVM", e);
        } finally {
            spec.clearPassword();
        }
    }

    /** Cheap equality check between passwords of this JVM; never sent. */
    static byte[] fingerprint(byte[] key, char[] password) {
        return hmac(key, new String(password).getBytes(StandardCharsets.UTF_8));
    }

    byte[] clientProof(byte[] authMessage) {
        return xor(clientKey, hmac(storedKey, authMessage));
    }

    boolean isClientProof(byte[] authMessage, byte[] proof) {
        if (proof.length != KEY_BYTES) {
            return false;
        }
        return MessageDigest.isEqual(storedKey, sha256(xor(proof, hmac(storedKey, authMessage))));
    }

    byte[] serverSignature(byte[] authMessage) {
        return hmac(serverKey, authMessage);
    }

    boolean isServerSignature(byte[] authMessage, byte[] signature) {
        return MessageDigest.isEqual(serverSignature(authMessage), signature);
    }

    private static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available in this JVM", e);
        }
    }

    private static byte[] sha256(byte[] message) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] result = new byte[a.length];
        for (int i = 0; i < a.length; i++) {
            result[i] = (byte) (a[i] ^ b[i]);
        }
        return result;
    }
}

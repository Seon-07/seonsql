package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScramSha256Test {
    private static final byte[] SALT = new byte[ScramSha256.SALT_BYTES];
    private static final byte[] AUTH_MESSAGE = "hello db=first challenge".getBytes(StandardCharsets.US_ASCII);

    @Test
    @DisplayName("the proof and the server signature match the example exchange of RFC 7677 section 3")
    void rfc7677Vector() {
        // given
        String nonce = "rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0";
        byte[] authMessage = ("n=user,r=rOprNGfwEbeRWgbNEkqO,r=" + nonce + ",s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096,c=biws,r=" + nonce)
                .getBytes(StandardCharsets.US_ASCII);
        byte[] salt = Base64.getDecoder().decode("W22ZaJ0SNY7soEsUEjb6gQ==");

        // when
        ScramSha256 client = ScramSha256.derive("pencil".toCharArray(), salt, 4096);
        ScramSha256 server = ScramSha256.forServer("pencil".toCharArray(), salt, 4096);

        // then
        byte[] proof = client.clientProof(authMessage);
        assertEquals("dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=", Base64.getEncoder().encodeToString(proof));
        assertEquals("6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=",
                Base64.getEncoder().encodeToString(server.serverSignature(authMessage)));
        assertTrue(server.isClientProof(authMessage, proof));
        assertTrue(client.isServerSignature(authMessage, server.serverSignature(authMessage)));
    }

    @Test
    @DisplayName("a wrong password fails on both sides")
    void wrongPassword() {
        // given
        ScramSha256 server = ScramSha256.forServer("right".toCharArray(), SALT, ScramSha256.MIN_ITERATIONS);
        ScramSha256 client = ScramSha256.forClient("wrong".toCharArray(), SALT, ScramSha256.MIN_ITERATIONS);

        // when / then
        assertFalse(server.isClientProof(AUTH_MESSAGE, client.clientProof(AUTH_MESSAGE)));
        assertFalse(client.isServerSignature(AUTH_MESSAGE, server.serverSignature(AUTH_MESSAGE)));
    }

    @Test
    @DisplayName("a proof or signature is bound to the exact handshake bytes and to its full length")
    void boundToHandshake() {
        // given
        ScramSha256 server = ScramSha256.forServer("secret".toCharArray(), SALT, ScramSha256.MIN_ITERATIONS);
        ScramSha256 client = ScramSha256.forClient("secret".toCharArray(), SALT, ScramSha256.MIN_ITERATIONS);
        byte[] proof = client.clientProof(AUTH_MESSAGE);
        byte[] signature = server.serverSignature(AUTH_MESSAGE);
        byte[] otherMessage = "hello db=other challenge".getBytes(StandardCharsets.US_ASCII);

        // when / then
        assertTrue(server.isClientProof(AUTH_MESSAGE, proof));
        assertTrue(client.isServerSignature(AUTH_MESSAGE, signature));
        assertFalse(server.isClientProof(otherMessage, proof));
        assertFalse(client.isServerSignature(otherMessage, signature));
        for (int length : new int[]{0, 31, 33}) {
            assertFalse(server.isClientProof(AUTH_MESSAGE, Arrays.copyOf(proof, length)));
            assertFalse(client.isServerSignature(AUTH_MESSAGE, Arrays.copyOf(signature, length)));
        }
        proof[31] ^= 1;
        assertFalse(server.isClientProof(AUTH_MESSAGE, proof));
    }

    @Test
    @DisplayName("the client refuses fewer than 10,000 or more than 1,000,000 iterations without deriving a key")
    void iterationRange() {
        for (int iterations : new int[]{Integer.MIN_VALUE, 0, 1, 4096, 9_999, 1_000_001, Integer.MAX_VALUE}) {
            SeonSqlException ex = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThrows(SeonSqlException.class,
                    () -> ScramSha256.forClient("secret".toCharArray(), SALT, iterations)));
            assertEquals(SqlState.PROTOCOL_VIOLATION, ex.getSqlState());
            assertFalse(ex.getMessage().contains("secret"));
        }
        ScramSha256.forClient("secret".toCharArray(), SALT, 10_000);
        ScramSha256.forClient("secret".toCharArray(), SALT, 1_000_000);
    }
}

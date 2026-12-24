package com.seon.seonsql.security;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Set;

public final class LicenseIssuer {
    private LicenseIssuer() {
    }

    public static KeyPair generateKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        return kpg.generateKeyPair();
    }

    public static String issue(PrivateKey privateKey, String subject, LocalDate expiresAt) throws Exception {
        return issue(privateKey, subject, expiresAt, LocalDate.now());
    }

    public static String issue(PrivateKey privateKey, String subject, LocalDate expiresAt, LocalDate issuedAt) throws Exception {
        String expPart = expiresAt == null ? "NEVER" : expiresAt.toString();
        String payload = "sub=" + subject + "|exp=" + expPart + "|iat=" + issuedAt;
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(payloadBytes);
        byte[] sigBytes = signer.sign();

        Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
        return LicenseVerifier.PREFIX + "." + urlEnc.encodeToString(payloadBytes) + "." + urlEnc.encodeToString(sigBytes);
    }

    public static PrivateKey loadPrivateKey(Path path) throws Exception {
        String b64 = Files.readString(path, StandardCharsets.UTF_8).replaceAll("\\s+", "");
        byte[] encoded = Base64.getDecoder().decode(b64);
        KeyFactory kf = KeyFactory.getInstance("Ed25519");
        return kf.generatePrivate(new PKCS8EncodedKeySpec(encoded));
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage:");
            System.err.println("  keygen <privateKeyPath> <publicKeyPath>");
            System.err.println("  issue <privateKeyPath> <subject> <yyyy-MM-dd|NEVER> [outFile]");
            System.exit(1);
        }
        String cmd = args[0];
        if ("keygen".equalsIgnoreCase(cmd) && args.length >= 3) {
            KeyPair kp = generateKeyPair();
            Path privPath = Path.of(args[1]);
            Path pubPath = Path.of(args[2]);
            if (privPath.getParent() != null) {
                Files.createDirectories(privPath.getParent());
            }
            if (pubPath.getParent() != null) {
                Files.createDirectories(pubPath.getParent());
            }
            Files.writeString(privPath, Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()) + "\n", StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(privPath, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
            }
            Files.writeString(pubPath, Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()) + "\n", StandardCharsets.UTF_8);
            System.out.println("Generated Ed25519 keypair:");
            System.out.println("  Private (DO NOT COMMIT): " + privPath.toAbsolutePath());
            System.out.println("  Public  (safe to embed): " + pubPath.toAbsolutePath());
            return;
        }
        if ("issue".equalsIgnoreCase(cmd) && args.length >= 3) {
            PrivateKey priv = loadPrivateKey(Path.of(args[1]));
            String subject = args[2];
            LocalDate today = LocalDate.now();
            LocalDate exp;
            if (args.length < 4 || args[3].isBlank() || "1Y".equalsIgnoreCase(args[3])) {
                exp = today.plusYears(1);
            } else if ("NEVER".equalsIgnoreCase(args[3])) {
                exp = null;
            } else {
                exp = LocalDate.parse(args[3]);
            }
            String token = issue(priv, subject, exp, today);
            if (args.length >= 5 && !args[4].isBlank()) {
                Path out = Path.of(args[4]);
                Files.writeString(out, token + "\n", StandardCharsets.UTF_8);
                try {
                    Files.setPosixFilePermissions(out, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException ignored) {
                }
            }
            System.out.println(token);
            return;
        }
        System.err.println("Invalid arguments");
        System.exit(1);
    }
}

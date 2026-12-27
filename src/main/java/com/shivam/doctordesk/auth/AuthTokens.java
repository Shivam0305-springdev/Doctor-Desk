package com.shivam.doctordesk.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Base64;

/**
 * Opaque-token helpers for refresh and password-reset tokens (issue
 * #33): 256 bits of {@link SecureRandom}, base64url-encoded for the
 * client; only the SHA-256 hex digest is ever stored or compared.
 */
final class AuthTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private AuthTokens() {
    }

    static String newOpaqueToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

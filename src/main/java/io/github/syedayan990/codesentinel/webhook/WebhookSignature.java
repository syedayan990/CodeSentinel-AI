package io.github.syedayan990.codesentinel.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Verifies GitHub's X-Hub-Signature-256 webhook signature.
 *
 * Signature format:
 * sha256={hex(HMAC-SHA256(secret, raw request body))}
 *
 * The signature must be computed over the exact bytes received.
 * Never use re-serialized JSON for signature verification.
 *
 * Signature comparison uses MessageDigest.isEqual to avoid
 * ordinary early-exit string comparisons.
 */
public final class WebhookSignature {

    static final String PREFIX = "sha256=";

    private static final int SHA256_HEX_LENGTH = 64;
    private static final int SHA256_BYTE_LENGTH = 32;

    private WebhookSignature() {
    }

    /**
     * Generates the GitHub-compatible HMAC-SHA256 signature.
     *
     * @param secret webhook secret
     * @param body exact raw request body
     * @return signature with sha256= prefix
     */
    public static String sign(String secret, byte[] body) {

        validateInputs(secret, body);

        byte[] digest = calculateHmac(secret, body);

        return PREFIX + HexFormat.of().formatHex(digest);
    }

    /**
     * Validates an incoming GitHub webhook signature.
     *
     * Returns false for:
     * - Missing or blank secret
     * - Missing body
     * - Missing signature header
     * - Malformed signature
     * - Incorrect signature
     */
    public static boolean valid(
            String secret,
            byte[] body,
            String header
    ) {

        if (secret == null
                || secret.isBlank()
                || body == null
                || header == null) {

            return false;
        }

        String signature = header.strip();

        // Validate signature format before doing HMAC calculation.
        if (!signature.startsWith(PREFIX)
                || signature.length() != PREFIX.length() + SHA256_HEX_LENGTH) {

            return false;
        }

        byte[] received;

        try {

            received = HexFormat.of().parseHex(
                    signature.substring(PREFIX.length())
            );

        } catch (IllegalArgumentException e) {

            return false;
        }

        if (received.length != SHA256_BYTE_LENGTH) {
            return false;
        }

        byte[] expected = calculateHmac(secret, body);

        // Constant-time comparison for the fixed-size digest.
        return MessageDigest.isEqual(expected, received);
    }

    /**
     * Calculates raw HMAC-SHA256 bytes.
     */
    private static byte[] calculateHmac(
            String secret,
            byte[] body
    ) {

        try {

            Mac mac = Mac.getInstance("HmacSHA256");

            SecretKeySpec key = new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            );

            mac.init(key);

            return mac.doFinal(body);

        } catch (GeneralSecurityException e) {

            throw new IllegalStateException(
                    "HmacSHA256 unavailable",
                    e
            );
        }
    }

    /**
     * Validates arguments for signature generation.
     */
    private static void validateInputs(
            String secret,
            byte[] body
    ) {

        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "Webhook secret must not be blank"
            );
        }

        if (body == null) {
            throw new IllegalArgumentException(
                    "Webhook request body must not be null"
            );
        }
    }
}
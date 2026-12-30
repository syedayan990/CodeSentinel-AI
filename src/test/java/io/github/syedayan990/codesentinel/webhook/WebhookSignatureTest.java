package io.github.syedayan990.codesentinel.webhook;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookSignatureTest {

    /** The example from GitHub's "Validating webhook deliveries" documentation. */
    static final String DOC_SECRET = "It's a Secret to Everybody";
    static final byte[] DOC_BODY = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    static final String DOC_SIGNATURE = "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17";

    @Test
    void matchesGitHubsDocumentedExample() {
        assertEquals(DOC_SIGNATURE, WebhookSignature.sign(DOC_SECRET, DOC_BODY));
        assertTrue(WebhookSignature.valid(DOC_SECRET, DOC_BODY, DOC_SIGNATURE));
        assertTrue(WebhookSignature.valid(DOC_SECRET, DOC_BODY, "  " + DOC_SIGNATURE.toUpperCase().replace("SHA256=", "sha256=") + " "));
    }

    @Test
    void anyChangeOrMissingPartFails() {
        assertFalse(WebhookSignature.valid(DOC_SECRET, "Hello, World?".getBytes(StandardCharsets.UTF_8), DOC_SIGNATURE), "body changed");
        assertFalse(WebhookSignature.valid("another secret value!", DOC_BODY, DOC_SIGNATURE), "other secret");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, null), "no header");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, DOC_SIGNATURE.replace("sha256=", "sha1=")), "wrong scheme");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, DOC_SIGNATURE.substring(0, 70)), "truncated");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, "sha256=" + "z".repeat(64)), "not hex");
        assertFalse(WebhookSignature.valid("", DOC_BODY, DOC_SIGNATURE), "no secret configured");
    }

    @Test
    void propertiesRejectWeakSecretsAndDefaultTheRest() {
        assertThrows(IllegalArgumentException.class, () -> new WebhookProperties("short", null, null, null));
        WebhookProperties p = new WebhookProperties(null, null, null, null);
        assertFalse(p.configured());
        assertEquals(Integer.valueOf(10_000_000), p.maxPayloadBytes());
        assertTrue(new WebhookProperties("0123456789abcdef", null, null, null).configured());
        assertThrows(IllegalArgumentException.class, () -> new WebhookProperties("0123456789abcdef", 100, null, null));
    }

    @Test
    void aMissingOrBlankSecretNeverValidates() {
        assertFalse(WebhookSignature.valid(null, DOC_BODY, DOC_SIGNATURE), "null secret");
        assertFalse(WebhookSignature.valid("   ", DOC_BODY, DOC_SIGNATURE), "blank secret");
        assertThrows(IllegalArgumentException.class, () -> WebhookSignature.sign(null, DOC_BODY));
        assertThrows(IllegalArgumentException.class, () -> WebhookSignature.sign(" ", DOC_BODY));
    }

    @Test
    void malformedOrWrongSignaturesAreRejected() {
        String flipped = DOC_SIGNATURE.substring(0, DOC_SIGNATURE.length() - 1) + "8";
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, flipped), "one hex digit wrong");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, ""), "empty header");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, "   "), "blank header");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, "sha256="), "prefix only");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, DOC_SIGNATURE.substring(7)), "hex without prefix");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, DOC_SIGNATURE + "00"), "too long");
        assertFalse(WebhookSignature.valid(DOC_SECRET, DOC_BODY, "sha256=" + "0".repeat(64)), "well-formed but wrong");
        assertFalse(WebhookSignature.valid(DOC_SECRET, null, DOC_SIGNATURE), "no body");
    }

    @Test
    void theExactRawBodyBytesAreSigned() {
        byte[] raw = "{\"zen\":\"Keep it logically awesome.\",\"hook_id\":1}".getBytes(StandardCharsets.UTF_8);
        String header = WebhookSignature.sign(DOC_SECRET, raw);
        assertTrue(WebhookSignature.valid(DOC_SECRET, raw.clone(), header), "same bytes");

        // Semantically equal JSON with different bytes must fail: never verify re-serialised JSON.
        assertFalse(WebhookSignature.valid(DOC_SECRET,
                "{ \"zen\": \"Keep it logically awesome.\", \"hook_id\": 1 }".getBytes(StandardCharsets.UTF_8), header),
                "re-serialised JSON");
        assertFalse(WebhookSignature.valid(DOC_SECRET,
                "{\"hook_id\":1,\"zen\":\"Keep it logically awesome.\"}".getBytes(StandardCharsets.UTF_8), header),
                "reordered keys");
        assertFalse(WebhookSignature.valid(DOC_SECRET,
                ("{\"zen\":\"Keep it logically awesome.\",\"hook_id\":1}\n").getBytes(StandardCharsets.UTF_8), header),
                "trailing newline");

        // Line endings and character encoding are part of the bytes.
        byte[] lf = "a\nb".getBytes(StandardCharsets.UTF_8);
        assertFalse(WebhookSignature.valid(DOC_SECRET, "a\r\nb".getBytes(StandardCharsets.UTF_8),
                WebhookSignature.sign(DOC_SECRET, lf)), "CRLF instead of LF");
        byte[] utf8 = "café".getBytes(StandardCharsets.UTF_8);
        assertFalse(WebhookSignature.valid(DOC_SECRET, "café".getBytes(StandardCharsets.ISO_8859_1),
                WebhookSignature.sign(DOC_SECRET, utf8)), "different encoding");
    }
}

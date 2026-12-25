package in.CodeSentinel.CodeSentinel_AI.guard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Part 9 Step 5: credential masking. All values are synthetic. A mask keeps the non-secret prefix (so the
 * reader knows WHAT was there) and never the value; placeholders and ordinary code are left alone.
 */
class SecretScannerTest {

    /** raw value -> the text that must remain after masking. */
    static final Map<String, String> TOKENS = Map.ofEntries(
            Map.entry("ghp_" + "a1B2c3D4e5".repeat(4), "ghp_****"),
            Map.entry("github_pat_" + "11ABCDEFG0_" + "x".repeat(20), "github_pat_****"),
            Map.entry("sk-proj-FAKEa1b2c3d4e5f6g7h8i9j0k1l2m3n4", "sk-proj-****"),
            Map.entry("sk_live_" + "a1b2c3d4e5f6g7h8i9", "sk_live_****"),
            Map.entry("AKIAIOSFODNN7EXAMPLE", "AKIA****"),
            Map.entry("ASIA0123456789ABCDEF", "ASIA****"),
            Map.entry("AIza" + "B".repeat(35), "AIza****"),
            Map.entry("xoxb-1234567890-abcdef", "xoxb-****"),
            Map.entry("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
                    "eyJ****"));

    @Test
    void knownTokenFormatsKeepOnlyTheirPrefix() {
        TOKENS.forEach((raw, masked) -> {
            SecretScanner.Result r = SecretScanner.scan("value: " + raw + " end");
            assertThat(r.text()).as(raw).isEqualTo("value: " + masked + " end");
            assertThat(r.masked()).as(raw).isEqualTo(1);
            assertThat(SecretScanner.containsSecret(raw)).as(raw).isTrue();
        });
    }

    @Test
    void credentialsInsideAUrlAreMasked() {
        String masked = SecretScanner.mask("jdbc:postgresql://admin:S3cretPass@db.internal:5432/app");
        assertThat(masked).doesNotContain("S3cretPass").contains("admin:****@db.internal");
    }

    @Test
    void secretNamedAssignmentsAreMasked() {
        assertThat(SecretScanner.mask("password = \"Sup3rSecretValue!\";")).isEqualTo("password = \"****\";");
        assertThat(SecretScanner.mask("spring.datasource.password=SuperSecret123!"))
                .isEqualTo("spring.datasource.password=****");
        assertThat(SecretScanner.mask("export API_TOKEN=a8f5f167f44f4964e6c998dee827110c"))
                .isEqualTo("export API_TOKEN=****");
        assertThat(SecretScanner.mask("clientSecret: Zx9vB7nQ2mL4kP8wR5tY")).isEqualTo("clientSecret: ****");
    }

    @Test
    void placeholdersAndOrdinaryCodeAreNotMasked() {
        for (String text : List.of(
                "password = \"${DB_PASSWORD}\"",
                "api_key = \"<your-key-here>\"",
                "password=changeme",
                "token = request.getHeader(\"Authorization\");",
                "String password = form.getPassword();",
                "The token parameter is logged in AuthFilter line 42.",
                "-----BEGIN PUBLIC KEY-----",
                "UUID 11111111-2222-3333-4444-555555555555",
                "SHA-256 a041dec0b67a4aad7adb372dbaf5142db1cf51c4c52ef2ba262d6fa9f7ede556")) {
            assertThat(SecretScanner.scan(text).masked()).as(text).isZero();
            assertThat(SecretScanner.mask(text)).as(text).isEqualTo(text);
        }
    }

    @Test
    void privateKeyBlocksKeepTheirMarkersAndLineCount() {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEpAIBAAKCAQEA0FAKE\nd2VsbCBmYWtl\n-----END RSA PRIVATE KEY-----";
        String masked = SecretScanner.mask("x\n" + pem + "\ny");

        assertThat(masked).doesNotContain("MIIEpAIBAAKCAQEA0FAKE").doesNotContain("d2VsbCBmYWtl")
                .contains("-----BEGIN RSA PRIVATE KEY-----", "-----END RSA PRIVATE KEY-----");
        assertThat(masked.split("\n", -1)).hasSize(("x\n" + pem + "\ny").split("\n", -1).length);

        String crlf = pem.replace("\n", "\r\n");
        assertThat(SecretScanner.mask(crlf)).doesNotContain("MIIEpAIBAAKCAQEA0FAKE").contains("\r\n");

        String pgp = "-----BEGIN PGP PRIVATE KEY BLOCK-----\nlQOYBGFAKE\n-----END PGP PRIVATE KEY BLOCK-----";
        assertThat(SecretScanner.mask(pgp)).doesNotContain("lQOYBGFAKE");
        // an unterminated block is masked to the end (fail closed)
        assertThat(SecretScanner.mask("-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1FAKE\nmore"))
                .doesNotContain("b3BlbnNzaC1FAKE").doesNotContain("more");
    }

    @Test
    void maskingIsIdempotentAndCountsEverySecret() {
        String text = "a=ghp_" + "a1B2c3D4e5".repeat(4) + " b=AKIAIOSFODNN7EXAMPLE password=\"Sup3rSecretValue!\"";
        SecretScanner.Result once = SecretScanner.scan(text);

        assertThat(once.masked()).isEqualTo(3);
        assertThat(SecretScanner.scan(once.text()).masked()).isZero();
        assertThat(SecretScanner.mask(once.text())).isEqualTo(once.text());
    }

    @Test
    void nullAndEmptyInput() {
        assertThat(SecretScanner.mask(null)).isNull();
        assertThat(SecretScanner.scan(null)).isEqualTo(new SecretScanner.Result(null, 0));
        assertThat(SecretScanner.scan("")).isEqualTo(new SecretScanner.Result("", 0));
        assertThat(SecretScanner.containsSecret(null)).isFalse();
        assertThat(SecretScanner.containsSecret("")).isFalse();
    }
}

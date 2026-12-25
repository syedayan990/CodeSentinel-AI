package in.CodeSentinel.CodeSentinel_AI.action;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Part 8 Step 10: obvious credentials are refused in proposals (offline; all values are fake). */
class ActionContentGuardTest {

    @Test
    void obviousCredentialsAreDetected() {
        List<String> secrets = List.of(
                "ghp_" + "a1B2c3D4e5".repeat(4),                         // GitHub classic token
                "gho_" + "Z".repeat(36),                                  // GitHub OAuth token
                "ghs_" + "0".repeat(30),
                "github_pat_" + "11ABCDEFG0_" + "x".repeat(20),           // fine-grained PAT
                "sk-" + "abcdefghijklmnopqrstuvwx",                        // OpenAI-style key
                "sk-proj-" + "Ab3_dE6-gH9".repeat(3),
                "AKIA" + "ABCDEFGHIJ234567",                               // AWS access key id
                "ASIA" + "0123456789ABCDEF",
                "-----BEGIN PRIVATE KEY-----",
                "-----BEGIN RSA PRIVATE KEY-----",
                "-----BEGIN OPENSSH PRIVATE KEY-----",
                "-----BEGIN PGP PRIVATE KEY BLOCK-----");

        for (String secret : secrets) {
            assertThat(ActionContentGuard.containsSecret(secret)).as(secret).isTrue();
            // also when buried inside ordinary Markdown
            assertThat(ActionContentGuard.containsSecret("Config in `app.yml`:\n\n    token: " + secret + "\n\nfix it"))
                    .as("embedded " + secret).isTrue();
        }
    }

    @Test
    void ordinaryReviewTextPasses() {
        List<String> ordinary = List.of(
                "",
                "   ",
                "The `token` parameter is logged in AuthFilter.java line 42; mask it before logging.",
                "Rotate the GitHub token and read it from an environment variable instead.",
                "Use scikit-learn (sk-learn) for the model; the ghp_ prefix check is missing.",
                "AKIA keys should never be committed; add a pre-commit secret scan.",
                "-----BEGIN PUBLIC KEY----- is fine to commit; private keys are not.",
                "SHA-256 a041dec0b67a4aad7adb372dbaf5142db1cf51c4c52ef2ba262d6fa9f7ede556",
                "UUID 11111111-2222-3333-4444-555555555555 in the error message");

        for (String text : ordinary) {
            assertThat(ActionContentGuard.containsSecret(text)).as(text).isFalse();
        }
        assertThat(ActionContentGuard.containsSecret(null)).isFalse();
    }
}

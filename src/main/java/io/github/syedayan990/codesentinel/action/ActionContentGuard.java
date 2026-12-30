package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.guard.HiddenText;
import io.github.syedayan990.codesentinel.guard.SecretScanner;

import java.util.regex.Pattern;

/**
 * Minimal check that a proposed title or body does not contain obvious credentials.
 * <p>
 * Detects common GitHub tokens, OpenAI-style API keys, AWS access key IDs,
 * and private-key blocks.
 * <p>
 * Refuses the proposal instead of redacting it, so a human never approves
 * text that differs from what the model wrote.
 * <p>
 * Broader secret detection and masking belong to the shared guardrails (guard package).
 */
public final class ActionContentGuard {

    private static final Pattern SECRET = Pattern.compile(
            "gh[pousr]_[A-Za-z0-9]{30,}"
                    + "|github_pat_[A-Za-z0-9_]{20,}"
                    + "|sk-[A-Za-z0-9_-]{20,}"
                    + "|(?:AKIA|ASIA)[0-9A-Z]{16}"
                    + "|-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----"
                    + "|-----BEGIN PGP PRIVATE KEY BLOCK-----"
    );

    private ActionContentGuard() {
        throw new AssertionError("Utility class must not be instantiated");
    }

    /**
     * Returns true when the supplied text contains a recognized secret pattern.
     * <p>
     * The union of the patterns above and
     * the shared {@link SecretScanner} (GitHub, OpenAI, AWS AKIA/ASIA, Google, Slack, Stripe, JWT, URL
     * credentials, PEM and PGP private keys, secret-named assignments). A match REFUSES the proposal; the
     * text is never silently rewritten.
     * <p>
     * Null input is treated as having no detected secret.
     */
    public static boolean containsSecret(String text) {
        return text != null && (SECRET.matcher(text).find() || SecretScanner.containsSecret(text));
    }

    /**
     * True when the text contains invisible Unicode (tag characters, bidi controls, zero-width
     * characters) that a human reviewer could not see. Such a proposal is refused, never cleaned.
     */
    public static boolean containsHiddenText(String text) {
        return HiddenText.containsAny(text);
    }
}
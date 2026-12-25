package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.guard.HiddenText;
import in.CodeSentinel.CodeSentinel_AI.guard.SecretScanner;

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
 * Broader secret detection and masking belong to the Part 9 guardrails.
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
     * Part 9: the union of the Part 8 patterns above (kept unchanged, so no earlier detection is lost) and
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
     * Part 9: true when the text contains invisible Unicode (tag characters, bidi controls, zero-width
     * characters) that a human reviewer could not see. Such a proposal is refused, never cleaned.
     */
    public static boolean containsHiddenText(String text) {
        return HiddenText.containsAny(text);
    }
}
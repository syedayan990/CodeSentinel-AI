package in.CodeSentinel.CodeSentinel_AI.github.app;

import java.util.Locale;

/**
 * Phase O2: how CodeSentinel gets access to repositories ({@code codesentinel.github.auth-mode}).
 * {@link #OAUTH} (the default) is exactly the behaviour before Phase O: the signed-in user's OAuth token.
 * {@link #APP}: per-repository, per-permission, short-lived installation tokens of the CodeSentinel GitHub App.
 * Sign-in is GitHub OAuth in both modes.
 */
public enum GitHubAuthMode {
    OAUTH, APP;

    /** "oauth" or "app" (any case); anything else is refused at startup, so a typo can never silently pick a mode. */
    public static GitHubAuthMode parse(String value) {
        String v = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "", "oauth" -> OAUTH;
            case "app" -> APP;
            default -> throw new IllegalStateException("codesentinel.github.auth-mode must be oauth or app");
        };
    }
}

package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

/**
 * Write-action settings (app.actions.*).
 * <p>
 * Registered through ConfigurationPropertiesScan.
 * Missing values use safe defaults; invalid explicit values fail startup.
 */
@ConfigurationProperties(prefix = "app.actions")
public record ActionProperties(
        Integer maxSteps,
        Integer maxTitleChars,
        Integer maxBodyChars,
        Duration approvalTtl,
        Duration outboxPollInterval,
        Integer outboxBatchSize,
        Integer outboxMaxAttempts,
        Duration outboxLease,
        Duration outboxRetryBase,
        Duration expirySweepInterval,
        String scopeUpgradeUrl
) {

    /**
     * Maximum model-generated body length.
     * Leaves room in the 10,000-character database column for the
     * CodeSentinel footer and approval marker.
     */
    static final int MAX_BODY_LIMIT = 9_000;

    private static final String PREFIX = "app.actions.";

    private static final Duration MIN_OUTBOX_LEASE = Duration.ofMinutes(2);

    private static final Duration MAX_RETRY_BASE = Duration.ofMinutes(10);

    private static final Duration MAX_SCHEDULE_INTERVAL = Duration.ofDays(1);

    private static final Set<String> ALLOWED_SCOPES =
            Set.of("public_repo", "repo");

    /**
     * Phase K3: the URL has no built-in default any more (no host is hard-coded in Java). application.yml builds it
     * from {@code APP_PUBLIC_BASE_URL}; {@link #defaults()} (tests) uses this reserved, never-resolvable host.
     */
    static final String TEST_SCOPE_UPGRADE_URL = "https://codesentinel.invalid/oauth2/authorization/github";

    public ActionProperties {

        // ----------------------------------------------------------
        // Defaults
        // ----------------------------------------------------------

        maxSteps = maxSteps == null ? 2 : maxSteps;

        maxTitleChars = maxTitleChars == null ? 200 : maxTitleChars;

        maxBodyChars = maxBodyChars == null ? 6_000 : maxBodyChars;

        approvalTtl = approvalTtl == null
                ? Duration.ofHours(24)
                : approvalTtl;

        outboxPollInterval = outboxPollInterval == null
                ? Duration.ofSeconds(2)
                : outboxPollInterval;

        outboxBatchSize = outboxBatchSize == null
                ? 5
                : outboxBatchSize;

        outboxMaxAttempts = outboxMaxAttempts == null
                ? 5
                : outboxMaxAttempts;

        outboxLease = outboxLease == null
                ? MIN_OUTBOX_LEASE
                : outboxLease;

        outboxRetryBase = outboxRetryBase == null
                ? Duration.ofSeconds(10)
                : outboxRetryBase;

        expirySweepInterval = expirySweepInterval == null
                ? Duration.ofMinutes(1)
                : expirySweepInterval;

        if (scopeUpgradeUrl == null || scopeUpgradeUrl.isBlank()) {
            throw invalid("scope-upgrade-url is required (application.yml builds it from APP_PUBLIC_BASE_URL).");
        }
        scopeUpgradeUrl = scopeUpgradeUrl.strip();

        // ----------------------------------------------------------
        // Integer validation
        // ----------------------------------------------------------

        between(
                "max-steps",
                maxSteps,
                1,
                AgentProperties.ABSOLUTE_MAX_STEPS
        );

        between(
                "max-title-chars",
                maxTitleChars,
                10,
                256
        );

        between(
                "max-body-chars",
                maxBodyChars,
                100,
                MAX_BODY_LIMIT
        );

        between(
                "outbox-batch-size",
                outboxBatchSize,
                1,
                100
        );

        between(
                "outbox-max-attempts",
                outboxMaxAttempts,
                1,
                20
        );

        // ----------------------------------------------------------
        // Approval TTL validation
        // ----------------------------------------------------------

        if (approvalTtl.compareTo(Duration.ofMinutes(1)) < 0
                || approvalTtl.compareTo(Duration.ofDays(30)) > 0) {

            throw invalid(
                    "approval-ttl must be between 1 minute and 30 days."
            );
        }

        // ----------------------------------------------------------
        // Scheduler interval validation
        // ----------------------------------------------------------

        schedulerInterval(
                "outbox-poll-interval",
                outboxPollInterval
        );

        schedulerInterval(
                "expiry-sweep-interval",
                expirySweepInterval
        );

        // ----------------------------------------------------------
        // Retry validation
        // ----------------------------------------------------------

        positive("outbox-retry-base", outboxRetryBase);

        if (outboxRetryBase.compareTo(MAX_RETRY_BASE) > 0) {

            throw invalid(
                    "outbox-retry-base must not exceed 10 minutes."
            );
        }

        // ----------------------------------------------------------
        // Outbox lease validation
        // ----------------------------------------------------------

        /*
         * Marker lookup can make multiple GitHub requests before
         * creating or adopting an issue/comment.
         *
         * Keep the lease at least 2 minutes to reduce the risk of
         * another worker taking over during a legitimate attempt.
         */
        if (outboxLease.compareTo(MIN_OUTBOX_LEASE) < 0) {

            throw invalid(
                    "outbox-lease must be at least 2 minutes."
            );
        }

        if (outboxLease.compareTo(MAX_SCHEDULE_INTERVAL) > 0) {

            throw invalid(
                    "outbox-lease must not exceed 1 day."
            );
        }

        // ----------------------------------------------------------
        // Scope upgrade URL validation
        // ----------------------------------------------------------

        validateScopeUpgradeUrl(scopeUpgradeUrl);
    }

    // --------------------------------------------------------------
    // Default factory
    // --------------------------------------------------------------

    public static ActionProperties defaults() {

        return new ActionProperties(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                TEST_SCOPE_UPGRADE_URL
        );
    }

    // --------------------------------------------------------------
    // Scope upgrade URL
    // --------------------------------------------------------------

    /**
     * Builds the GitHub authorization URL for an allowed write scope.
     */
    public String scopeUpgradeUrl(String scope) {

        if (scope == null || !ALLOWED_SCOPES.contains(scope)) {

            throw new IllegalArgumentException(
                    "Unsupported GitHub scope."
            );
        }

        return scopeUpgradeUrl + "?scope_upgrade=" + scope;
    }

    private static void validateScopeUpgradeUrl(String value) {

        final URI uri;

        try {

            uri = URI.create(value);

        } catch (IllegalArgumentException e) {

            throw invalid(
                    "scope-upgrade-url must be a valid absolute URL."
            );
        }

        String scheme = uri.getScheme();
        String host = uri.getHost();

        if (!uri.isAbsolute()
                || host == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {

            throw invalid(
                    "scope-upgrade-url must be absolute and must not contain credentials, a query or a fragment."
            );
        }

        boolean https = "https".equalsIgnoreCase(scheme);

        boolean localHttp = "http".equalsIgnoreCase(scheme)
                && isLocalhost(host);

        if (!https && !localHttp) {

            throw invalid(
                    "scope-upgrade-url must use HTTPS, except for localhost development."
            );
        }

        String path = uri.getPath();

        if (path == null
                || !path.endsWith("/oauth2/authorization/github")) {

            throw invalid(
                    "scope-upgrade-url must end with /oauth2/authorization/github."
            );
        }
    }

    private static boolean isLocalhost(String host) {

        String normalized = host
                .replace("[", "")
                .replace("]", "");

        return normalized.equalsIgnoreCase("localhost")
                || normalized.equals("127.0.0.1")
                || normalized.equals("::1");
    }

    // --------------------------------------------------------------
    // Validation helpers
    // --------------------------------------------------------------

    private static void between(
            String name,
            int value,
            int min,
            int max
    ) {

        if (value < min || value > max) {

            throw invalid(
                    name + " must be between " + min
                            + " and " + max
                            + " (was " + value + ")."
            );
        }
    }

    private static void positive(String name, Duration duration) {

        if (duration == null
                || duration.isZero()
                || duration.isNegative()) {

            throw invalid(
                    name + " must be positive."
            );
        }
    }

    private static void schedulerInterval(
            String name,
            Duration duration
    ) {

        positive(name, duration);

        if (duration.toMillis() < 1) {

            throw invalid(
                    name + " must be at least 1 millisecond."
            );
        }

        if (duration.compareTo(MAX_SCHEDULE_INTERVAL) > 0) {

            throw invalid(
                    name + " must not exceed 1 day."
            );
        }
    }

    private static IllegalArgumentException invalid(String message) {

        return new IllegalArgumentException(
                PREFIX + message
        );
    }
}
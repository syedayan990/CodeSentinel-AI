package in.CodeSentinel.CodeSentinel_AI.action;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 8 Step 10: app.actions.* defaults and startup validation (offline, no Spring context). */
class ActionPropertiesTest {

    /** All values null (defaults) except those set by {@code override}. */
    private static final class Values {
        Integer maxSteps, maxTitleChars, maxBodyChars, outboxBatchSize, outboxMaxAttempts;
        Duration approvalTtl, outboxPollInterval, outboxLease, outboxRetryBase, expirySweepInterval;
        // Phase K3: the URL is now required (no built-in localhost default); other cases keep a valid one
        String scopeUpgradeUrl = ActionProperties.TEST_SCOPE_UPGRADE_URL;

        ActionProperties build() {
            return new ActionProperties(maxSteps, maxTitleChars, maxBodyChars, approvalTtl, outboxPollInterval,
                    outboxBatchSize, outboxMaxAttempts, outboxLease, outboxRetryBase, expirySweepInterval,
                    scopeUpgradeUrl);
        }
    }

    private static ActionProperties with(Consumer<Values> override) {
        Values v = new Values();
        override.accept(v);
        return v.build();
    }

    @Test
    void defaults() {
        ActionProperties p = ActionProperties.defaults();

        assertThat(p.maxSteps()).isEqualTo(2);
        assertThat(p.maxTitleChars()).isEqualTo(200);
        assertThat(p.maxBodyChars()).isEqualTo(6_000);
        assertThat(p.approvalTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(p.outboxPollInterval()).isEqualTo(Duration.ofSeconds(2));
        assertThat(p.outboxBatchSize()).isEqualTo(5);
        assertThat(p.outboxMaxAttempts()).isEqualTo(5);
        assertThat(p.outboxLease()).isEqualTo(Duration.ofMinutes(2));
        assertThat(p.outboxRetryBase()).isEqualTo(Duration.ofSeconds(10));
        assertThat(p.expirySweepInterval()).isEqualTo(Duration.ofMinutes(1));
        // Phase K3: no host is hard-coded in Java any more; defaults() (tests) uses a reserved .invalid host
        assertThat(p.scopeUpgradeUrl()).isEqualTo("https://codesentinel.invalid/oauth2/authorization/github");

        assertThat(p.scopeUpgradeUrl("public_repo"))
                .isEqualTo("https://codesentinel.invalid/oauth2/authorization/github?scope_upgrade=public_repo");
        assertThat(p.scopeUpgradeUrl("repo"))
                .isEqualTo("https://codesentinel.invalid/oauth2/authorization/github?scope_upgrade=repo");
        for (String bad : new String[]{null, "", "admin:org", "repo public_repo", "delete_repo"}) {
            assertThatThrownBy(() -> p.scopeUpgradeUrl(bad)).as(String.valueOf(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Phase K3: a blank URL now fails startup (was: fell back to a localhost default);
        // HTTPS, local http and surrounding whitespace are accepted
        assertThatThrownBy(() -> with(v -> v.scopeUpgradeUrl = "  "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("APP_PUBLIC_BASE_URL");
        assertThat(with(v -> v.scopeUpgradeUrl = "http://localhost:8080/oauth2/authorization/github").scopeUpgradeUrl())
                .isEqualTo("http://localhost:8080/oauth2/authorization/github");
        assertThat(with(v -> v.scopeUpgradeUrl = " https://cs.example.com/oauth2/authorization/github ")
                .scopeUpgradeUrl()).isEqualTo("https://cs.example.com/oauth2/authorization/github");
    }

    @Test
    void invalidValuesFailStartup() {
        Object[][] cases = {
                {"max-steps", (Consumer<Values>) v -> v.maxSteps = 0},
                {"max-steps", (Consumer<Values>) v -> v.maxSteps = 16},
                {"max-title-chars", (Consumer<Values>) v -> v.maxTitleChars = 9},
                {"max-title-chars", (Consumer<Values>) v -> v.maxTitleChars = 257},
                {"max-body-chars", (Consumer<Values>) v -> v.maxBodyChars = 99},
                {"max-body-chars", (Consumer<Values>) v -> v.maxBodyChars = 9_001},
                {"outbox-batch-size", (Consumer<Values>) v -> v.outboxBatchSize = 0},
                {"outbox-max-attempts", (Consumer<Values>) v -> v.outboxMaxAttempts = 21},
                {"approval-ttl", (Consumer<Values>) v -> v.approvalTtl = Duration.ofSeconds(59)},
                {"approval-ttl", (Consumer<Values>) v -> v.approvalTtl = Duration.ofDays(31)},
                {"outbox-poll-interval", (Consumer<Values>) v -> v.outboxPollInterval = Duration.ZERO},
                {"expiry-sweep-interval", (Consumer<Values>) v -> v.expirySweepInterval = Duration.ofSeconds(-1)},
                {"outbox-retry-base", (Consumer<Values>) v -> v.outboxRetryBase = Duration.ofMinutes(11)},
                {"outbox-lease", (Consumer<Values>) v -> v.outboxLease = Duration.ofSeconds(119)},
                {"outbox-lease", (Consumer<Values>) v -> v.outboxLease = Duration.ofDays(2)},
                {"scope-upgrade-url", (Consumer<Values>) v -> v.scopeUpgradeUrl = "http://cs.example.com/oauth2/authorization/github"},
                {"scope-upgrade-url", (Consumer<Values>) v -> v.scopeUpgradeUrl = "https://cs.example.com/login"},
                {"scope-upgrade-url", (Consumer<Values>) v -> v.scopeUpgradeUrl = "https://cs.example.com/oauth2/authorization/github?x=1"},
                {"scope-upgrade-url", (Consumer<Values>) v -> v.scopeUpgradeUrl = "https://u:p@cs.example.com/oauth2/authorization/github"},
                {"scope-upgrade-url", (Consumer<Values>) v -> v.scopeUpgradeUrl = "/oauth2/authorization/github"},
        };
        for (Object[] c : cases) {
            @SuppressWarnings("unchecked")
            Consumer<Values> override = (Consumer<Values>) c[1];
            assertThatThrownBy(() -> with(override)).as((String) c[0])
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("app.actions.")
                    .hasMessageContaining((String) c[0]);
        }
        // boundaries are inclusive
        assertThat(with(v -> {
            v.maxSteps = 1;
            v.maxBodyChars = 9_000;
            v.approvalTtl = Duration.ofMinutes(1);
            v.outboxLease = Duration.ofMinutes(2);
            v.outboxRetryBase = Duration.ofMinutes(10);
        }).maxBodyChars()).isEqualTo(9_000);
    }
}

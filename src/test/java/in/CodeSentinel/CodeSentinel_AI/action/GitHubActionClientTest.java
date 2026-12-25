package in.CodeSentinel.CodeSentinel_AI.action;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Part 8 Step 10: pure parts of the GitHub write client (no HTTP, no token). */
class GitHubActionClientTest {

    @Test
    void scopesAreParsedFromTheHeader() {
        assertThat(GitHubActionClient.parseScopes("repo, read:user,  public_repo"))
                .containsExactlyInAnyOrder("repo", "read:user", "public_repo");
        assertThat(GitHubActionClient.parseScopes("read:user,user:email"))
                .containsExactlyInAnyOrder("read:user", "user:email");
        assertThat(GitHubActionClient.parseScopes(" public_repo ")).containsExactly("public_repo");
        assertThat(GitHubActionClient.parseScopes(null)).isEmpty();
        assertThat(GitHubActionClient.parseScopes("")).isEmpty();
        assertThat(GitHubActionClient.parseScopes(" , ,")).isEmpty();
    }

    @Test
    void writeNeedsPublicRepoOrRepo() {
        assertThat(GitHubActionClient.requiredScope(false)).isEqualTo("public_repo");
        assertThat(GitHubActionClient.requiredScope(true)).isEqualTo("repo");

        // public repositories: public_repo or repo
        assertThat(GitHubActionClient.canWrite(Set.of("public_repo"), false)).isTrue();
        assertThat(GitHubActionClient.canWrite(Set.of("repo"), false)).isTrue();
        // private repositories: only repo
        assertThat(GitHubActionClient.canWrite(Set.of("repo"), true)).isTrue();
        assertThat(GitHubActionClient.canWrite(Set.of("public_repo"), true)).isFalse();
        // read-only logins cannot write anywhere
        for (boolean privateRepo : new boolean[]{false, true}) {
            assertThat(GitHubActionClient.canWrite(Set.of("read:user", "user:email"), privateRepo)).isFalse();
            assertThat(GitHubActionClient.canWrite(Set.of(), privateRepo)).isFalse();
            assertThat(GitHubActionClient.canWrite(null, privateRepo)).isFalse();
            assertThat(GitHubActionClient.canWrite(Set.of("repo:status", "public_repo:x"), privateRepo)).isFalse();
        }
    }

    @Test
    void statusCodesMapToStableCodesAndRetryability() {
        HttpHeaders exhausted = new HttpHeaders();
        exhausted.add("X-RateLimit-Remaining", "0");
        HttpHeaders retryAfter = new HttpHeaders();
        retryAfter.add("Retry-After", "30");

        expect(429, null, ActionErrorCode.GITHUB_RATE_LIMITED, true);
        expect(403, exhausted, ActionErrorCode.GITHUB_RATE_LIMITED, true);
        expect(403, retryAfter, ActionErrorCode.GITHUB_RATE_LIMITED, true);
        expect(403, new HttpHeaders(), ActionErrorCode.GITHUB_ACCESS_DENIED, false);
        expect(401, null, ActionErrorCode.GITHUB_REAUTH_REQUIRED, false);
        expect(404, null, ActionErrorCode.GITHUB_NOT_FOUND, false);
        expect(410, null, ActionErrorCode.ISSUES_DISABLED, false);
        expect(422, null, ActionErrorCode.GITHUB_VALIDATION_FAILED, false);
        for (int code : new int[]{408, 425, 500, 502, 503, 504}) {
            expect(code, null, ActionErrorCode.GITHUB_UNAVAILABLE, true);
        }
        for (int code : new int[]{400, 409, 418, 451}) {
            expect(code, null, ActionErrorCode.GITHUB_UNEXPECTED_RESPONSE, false);
        }
    }

    private static void expect(int status, HttpHeaders headers, ActionErrorCode code, boolean retryable) {
        GitHubActionException e = GitHubActionClient.map(HttpStatusCode.valueOf(status), headers);
        assertThat(e.code()).as("HTTP " + status).isEqualTo(code);
        assertThat(e.retryable()).as("HTTP " + status + " retryable").isEqualTo(retryable);
        // only the stable code is exposed: no response body, URL or cause
        assertThat(e.getMessage()).isEqualTo(code.name());
        assertThat(e.getCause()).isNull();
        assertThat(e.getStackTrace()).isEmpty();
    }

    @Test
    void errorCodesFitTheVarchar60Column() {
        for (ActionErrorCode c : ActionErrorCode.values()) {
            assertThat(c.name()).as(c.name()).hasSizeLessThanOrEqualTo(60).matches("[A-Z0-9_]+");
        }
    }
}

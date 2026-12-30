package io.github.syedayan990.codesentinel.github;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link GitHubClient#compareCommits} against {@link MockRestServiceServer} (no network, no real GitHub).
 * <p>
 * GitHubClient builds its RestClient internally, so the test mutates that same client (keeping its base URL,
 * default headers and error-status handler) and binds the mock server to it. Only the transport is replaced.
 * The token is a fake value returned by a mocked TokenVault.
 */
class GitHubClientCompareTest {

    private static final String API = "https://api.github.test";
    private static final String TOKEN = "gho_unit_test_token_not_real";
    private static final String BASE = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);

    private TokenVault vault;
    private GitHubClient client;
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        vault = mock(TokenVault.class);
        when(vault.getAccessToken(7L, TokenVault.GITHUB)).thenReturn(TOKEN);
        client = new GitHubClient(vault, API);

        RestClient production = (RestClient) ReflectionTestUtils.getField(client, "http");
        RestClient.Builder builder = production.mutate();
        server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(client, "http", builder.build());
    }

    private static String compareUrl(String base, String head) {
        return API + "/repos/octo/hello-world/compare/" + base + "..." + head;
    }

    // ------------------------------------------------------------------ URL, headers and mapping

    @Test
    void theCompareUrlIsBaseThreeDotsHeadAndTheResponseIsMapped() {
        server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github+json"))
                .andExpect(header("X-GitHub-Api-Version", "2022-11-28"))
                .andRespond(withSuccess("""
                        {"status": "ahead", "ahead_by": 3, "behind_by": 0, "total_commits": 3,
                         "url": "ignored", "commits": [{"sha": "ignored"}],
                         "files": [
                           {"sha": "s1", "filename": "src/A.java", "status": "modified", "additions": 1, "patch": "@@"},
                           {"sha": "s2", "filename": "src/New.java", "status": "renamed",
                            "previous_filename": "src/Old.java"},
                           {"sha": "s3", "filename": "src/C.java", "status": "removed"}
                         ]}""", MediaType.APPLICATION_JSON));

        GitHubCompare c = client.compareCommits(7L, "octo/hello-world", BASE, HEAD);

        assertThat(c.status()).isEqualTo("ahead");
        assertThat(c.aheadBy()).isEqualTo(3);
        assertThat(c.behindBy()).isZero();
        assertThat(c.totalCommits()).isEqualTo(3);
        assertThat(c.files()).containsExactly(
                new GitHubCompareFile("src/A.java", "modified", null, "s1"),
                new GitHubCompareFile("src/New.java", "renamed", "src/Old.java", "s2"),
                new GitHubCompareFile("src/C.java", "removed", null, "s3"));
        server.verify();
        verify(vault).getAccessToken(7L, TokenVault.GITHUB);
    }

    @Test
    void shortAndUpperCaseShasAreAcceptedAndSentUnchanged() {
        String base = "ABCDEF1";
        String head = "0123456789abcdef0123456789ABCDEF01234567";
        server.expect(once(), requestTo(compareUrl(base, head)))
                .andRespond(withSuccess(
                        "{\"status\":\"identical\",\"ahead_by\":0,\"behind_by\":0,\"total_commits\":0,\"files\":[]}",
                        MediaType.APPLICATION_JSON));

        GitHubCompare c = client.compareCommits(7L, "octo/hello-world", base, head);

        assertThat(c.status()).isEqualTo("identical");
        server.verify();
    }

    @Test
    void aResponseWithoutFilesMapsToAnEmptyList() {
        server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                .andRespond(withSuccess("{\"status\":\"diverged\",\"ahead_by\":1,\"behind_by\":2,\"total_commits\":3}",
                        MediaType.APPLICATION_JSON));

        GitHubCompare c = client.compareCommits(7L, "octo/hello-world", BASE, HEAD);

        assertThat(c.status()).isEqualTo("diverged");
        assertThat(c.behindBy()).isEqualTo(2);
        assertThat(c.files()).isEmpty();
    }

    // ------------------------------------------------------------------ validation (no request is sent)

    @Test
    void invalidShasAreRejectedBeforeAnyTokenUseOrRequest() {
        String[] invalid = {null, "", "abc123", "a".repeat(41), "g".repeat(40), "main", "HEAD~1",
                "refs/heads/main", "aaaaaaa...bbbbbbb", " " + BASE, BASE + "\n", "../../../etc", "%2e%2e"};
        for (String bad : invalid) {
            for (String[] pair : new String[][]{{bad, HEAD}, {BASE, bad}}) {
                assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", pair[0], pair[1]))
                        .as("base=%s head=%s", pair[0], pair[1])
                        .isInstanceOfSatisfying(ApiException.class, e -> {
                            assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                            assertThat(e.getCode()).isEqualTo("INVALID_COMMIT_SHA");
                        });
            }
        }
        verify(vault, never()).getAccessToken(anyLong(), any());
        server.verify(); // no expectations, so any request would have failed the test
    }

    @Test
    void anInvalidRepositoryNameIsRejectedBeforeAnyRequest() {
        for (String name : Arrays.asList(null, "", "octo", "octo/", "/repo", "a/b/c", "../repo", "octo/..")) {
            assertThatThrownBy(() -> client.compareCommits(7L, name, BASE, HEAD))
                    .as("name %s", name)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.getCode()).isEqualTo("INVALID_REPO_NAME"));
        }
        verify(vault, never()).getAccessToken(anyLong(), any());
        server.verify();
    }

    // ------------------------------------------------------------------ bad or failed responses

    @Test
    void aResponseWithoutAStatusIsABadGateway() {
        String counts = "\"ahead_by\":0,\"behind_by\":0,\"total_commits\":0";
        for (String body : new String[]{"{" + counts + "}", "{" + counts + ",\"files\":[]}",
                "{" + counts + ",\"status\":null}"}) {
            server.reset();
            server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                    .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

            assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                    .as("body %s", body)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(e.getCode()).isEqualTo("GITHUB_ERROR");
                    });
        }
    }

    /**
     * Regression: the counts used to be primitive int, and Jackson 3 (FAIL_ON_NULL_FOR_PRIMITIVES) then threw a raw
     * RestClientException that IncrementalIndexer did not treat as "fall back to a full index".
     */
    @Test
    void aResponseMissingTheCommitCountsIsABadGatewayLikeAnyOtherMalformedResponse() {
        String[] bodies = {
                // each count missing on its own
                "{\"status\":\"ahead\",\"behind_by\":0,\"total_commits\":1,\"files\":[]}",
                "{\"status\":\"ahead\",\"ahead_by\":1,\"total_commits\":1,\"files\":[]}",
                "{\"status\":\"ahead\",\"ahead_by\":1,\"behind_by\":0,\"files\":[]}",
                // each count explicitly null
                "{\"status\":\"ahead\",\"ahead_by\":null,\"behind_by\":0,\"total_commits\":1}",
                "{\"status\":\"ahead\",\"ahead_by\":1,\"behind_by\":null,\"total_commits\":1}",
                "{\"status\":\"ahead\",\"ahead_by\":1,\"behind_by\":0,\"total_commits\":null}",
                // all three missing, with and without a status
                "{\"status\":\"ahead\",\"files\":[]}",
                "{}",
        };
        for (String body : bodies) {
            server.reset();
            server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                    .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

            assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                    .as("body %s", body)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(e.getCode()).isEqualTo("GITHUB_ERROR");
                        assertThat(e.getMessage()).isEqualTo("Could not compare commits");
                    });
            server.verify();
        }
    }

    @Test
    void aBlankStatusIsABadGateway() {
        for (String status : new String[]{"", "   "}) {
            server.reset();
            server.expect(once(), requestTo(compareUrl(BASE, HEAD))).andRespond(withSuccess(
                    "{\"status\":\"" + status + "\",\"ahead_by\":1,\"behind_by\":0,\"total_commits\":1}",
                    MediaType.APPLICATION_JSON));

            assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                    .as("status '%s'", status)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.getCode()).isEqualTo("GITHUB_ERROR"));
        }
    }

    @Test
    void zeroCountsAreValid() {
        // 0 is a real value (e.g. "identical"), not a missing one.
        server.expect(once(), requestTo(compareUrl(BASE, HEAD))).andRespond(withSuccess(
                "{\"status\":\"identical\",\"ahead_by\":0,\"behind_by\":0,\"total_commits\":0,\"files\":[]}",
                MediaType.APPLICATION_JSON));

        GitHubCompare c = client.compareCommits(7L, "octo/hello-world", BASE, HEAD);

        assertThat(c.aheadBy()).isZero();
        assertThat(c.behindBy()).isZero();
        assertThat(c.totalCommits()).isZero();
    }

    @Test
    void anEmptyBodyIsABadGateway() {
        server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                .andRespond(withSuccess().contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test
    void gitHubErrorsGoThroughTheExistingErrorMapping() {
        Object[][] cases = {
                {HttpStatus.NOT_FOUND, "GITHUB_NOT_FOUND"},
                {HttpStatus.UNAUTHORIZED, "GITHUB_REAUTH_REQUIRED"},
                {HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED"},
                {HttpStatus.FORBIDDEN, "GITHUB_FORBIDDEN"},
                {HttpStatus.INTERNAL_SERVER_ERROR, "GITHUB_ERROR"},
        };
        for (Object[] c : cases) {
            server.reset();
            server.expect(once(), requestTo(compareUrl(BASE, HEAD))).andRespond(withStatus((HttpStatus) c[0]));

            assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                    .as("HTTP %s", c[0])
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(c[1]));
        }
    }

    @Test
    void aRateLimit403IsReportedAsRateLimitedNotForbidden() {
        HttpHeaders h = new HttpHeaders();
        h.add("X-RateLimit-Remaining", "0");
        server.expect(once(), requestTo(compareUrl(BASE, HEAD)))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).headers(h));

        assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo("GITHUB_RATE_LIMITED"));
    }

    @Test
    void theTokenNeverAppearsInTheResultOrErrors() {
        server.expect(once(), requestTo(compareUrl(BASE, HEAD))).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.compareCommits(7L, "octo/hello-world", BASE, HEAD))
                .satisfies(e -> assertThat(String.valueOf(e.getMessage())).doesNotContain(TOKEN));
    }
}

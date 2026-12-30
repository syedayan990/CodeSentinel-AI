package io.github.syedayan990.codesentinel.agent.github;

import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.ToolInputException;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** The read-only PR client against a mocked HTTP server (no network, no real GitHub). */
class GitHubPrClientTest {

    private static final String BASE = "https://api.github.test";
    private static final String TOKEN = "ghp_test_token_never_returned";
    private static final String HEAD = "a".repeat(40);
    private static final String BASE_SHA = "b".repeat(40);

    private MockRestServiceServer server;
    private GitHubPrClient client;
    private final AtomicInteger tokenUses = new AtomicInteger();

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        GitHubTokenSource tokens = new GitHubTokenSource() {
            @Override
            public <T> T withToken(long userId, TokenCallback<T> callback) {
                assertThat(userId).isEqualTo(7L);
                tokenUses.incrementAndGet();
                return callback.apply(TOKEN);
            }
        };
        client = new GitHubPrClient(tokens, BASE, builder);
    }

    private static String pr(int number, String head, String base, int changed) {
        return """
                {"number": %d, "state": "open", "title": "ignored", "head": {"sha": "%s", "ref": "feature"},
                 "base": {"sha": "%s", "ref": "main"}, "changed_files": %d}""".formatted(number, head, base, changed);
    }

    private static String files(int from, int count) {
        List<String> items = new ArrayList<>();
        for (int i = from; i < from + count; i++) {
            items.add("{\"filename\":\"src/F" + i + ".java\",\"status\":\"modified\",\"patch\":\"@@ secret source\"}");
        }
        return "[" + String.join(",", items) + "]";
    }

    private void expectPr(String head, String base, int changed) {
        server.expect(once(), requestTo(BASE + "/repos/o/r/pulls/3")).andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andRespond(withSuccess(pr(3, head, base, changed), MediaType.APPLICATION_JSON));
    }

    // ------------------------------------------------------------------ PR metadata

    @Test
    void pullRequestMetadataIsParsedWithHeadAndBaseShas() {
        expectPr(HEAD, BASE_SHA, 2);
        GitHubPrClient.PullRequest p = client.getPullRequest(7L, "o/r", 3);
        assertThat(p).isEqualTo(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE_SHA, "main", 2));
        assertThat(p.toString()).doesNotContain(TOKEN);
        assertThat(tokenUses).hasValue(1);
        server.verify();
    }

    @Test
    void malformedPrResponsesAreRefused() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3"))
                .andRespond(withSuccess(pr(3, "main", BASE_SHA, 1), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.getPullRequest(7L, "o/r", 3)).isInstanceOfSatisfying(GitHubPrException.class,
                e -> assertThat(e.code()).isEqualTo(AgentErrorCode.TOOL_FAILED));
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3"))
                .andRespond(withSuccess(pr(4, HEAD, BASE_SHA, 1), MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.getPullRequest(7L, "o/r", 3)).isInstanceOf(GitHubPrException.class);
    }

    @Test
    void snapshotMismatchIsRejected() {
        expectPr("c".repeat(40), BASE_SHA, 1);
        assertThatThrownBy(() -> client.assertSnapshot(7L, "o/r", 3, HEAD, BASE_SHA))
                .isInstanceOfSatisfying(GitHubPrException.class,
                        e -> assertThat(e.code()).isEqualTo(AgentErrorCode.PR_CHANGED_DURING_REVIEW));
        server.reset();
        expectPr(HEAD, "d".repeat(40), 1);
        assertThatThrownBy(() -> client.assertSnapshot(7L, "o/r", 3, HEAD, BASE_SHA))
                .isInstanceOfSatisfying(GitHubPrException.class,
                        e -> assertThat(e.code()).isEqualTo(AgentErrorCode.PR_CHANGED_DURING_REVIEW));
        server.reset();
        expectPr(HEAD, BASE_SHA, 1);
        assertThat(client.assertSnapshot(7L, "o/r", 3, HEAD, BASE_SHA).headSha()).isEqualTo(HEAD);
    }

    // ------------------------------------------------------------------ changed files

    @Test
    void changedFilesArePagedAndCompleteWhenTheListEnds() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3/files?per_page=100&page=1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(files(0, 100), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3/files?per_page=100&page=2")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(files(100, 30), MediaType.APPLICATION_JSON));
        GitHubPrClient.PullRequest p = new GitHubPrClient.PullRequest(3, "open", HEAD, BASE_SHA, "main", 130);
        GitHubPrClient.ChangedFiles r = client.listChangedFiles(7L, "o/r", p, 300);
        assertThat(r.files()).hasSize(130);
        assertThat(r.complete()).isTrue();
        assertThat(r.exceedsLimit()).isFalse();
        assertThat(r.files().get(129)).isEqualTo(new GitHubPrClient.ChangedFile("src/F129.java", "modified"));
        server.verify();
    }

    @Test
    void stopsAtMaxPrFilesPlusOneAndReportsOverflow() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3/files?per_page=100&page=1"))
                .andRespond(withSuccess(files(0, 100), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3/files?per_page=100&page=2"))
                .andRespond(withSuccess(files(100, 100), MediaType.APPLICATION_JSON));
        // maxFiles 150 -> at most 151 names are needed; a third page is never requested
        GitHubPrClient.PullRequest p = new GitHubPrClient.PullRequest(3, "open", HEAD, BASE_SHA, "main", 900);
        GitHubPrClient.ChangedFiles r = client.listChangedFiles(7L, "o/r", p, 150);
        assertThat(r.files()).hasSize(150);
        assertThat(r.exceedsLimit()).isTrue();
        assertThat(r.complete()).isFalse();
        server.verify();
    }

    @Test
    void aListThatDisagreesWithThePrFileCountIsNotComplete() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3/files?per_page=100&page=1"))
                .andRespond(withSuccess(files(0, 3), MediaType.APPLICATION_JSON));
        GitHubPrClient.PullRequest p = new GitHubPrClient.PullRequest(3, "open", HEAD, BASE_SHA, "main", 4);
        GitHubPrClient.ChangedFiles r = client.listChangedFiles(7L, "o/r", p, 300);
        assertThat(r.complete()).isFalse();
        assertThat(r.exceedsLimit()).isFalse();
    }

    // ------------------------------------------------------------------ diff and files

    @Test
    void diffIsRequestedAsDiffMediaTypeAndBounded() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3")).andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.diff"))
                .andRespond(withSuccess("diff --git a/x b/x\n+line\n", MediaType.TEXT_PLAIN));
        GitHubPrClient.DiffText d = client.getDiff(7L, "o/r", 3, 10);
        assertThat(d.text()).isEqualTo("diff --git");
        assertThat(d.truncated()).isTrue();
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3")).andRespond(withSuccess("small", MediaType.TEXT_PLAIN));
        assertThat(client.getDiff(7L, "o/r", 3, 10)).isEqualTo(new GitHubPrClient.DiffText("small", false));
    }

    @Test
    void fileIsReadAtThePinnedCommitWithEncodedSegments() {
        server.expect(requestTo(BASE + "/repos/o/r/contents/src/my%20dir/A%7Bx%7D.java?ref=" + HEAD))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.raw+json"))
                .andRespond(withSuccess("class A {}\n", MediaType.parseMediaType("application/vnd.github.raw+json")));
        assertThat(client.getFileAtCommit(7L, "o/r", "src/my dir/A{x}.java", HEAD)).isEqualTo("class A {}\n");
        server.verify();
    }

    @Test
    void fileReadsRefuseBranchNamesUnsafePathsDirectoriesAndBinaries() {
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "A.java", "main")).isInstanceOf(ToolInputException.class);
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "../A.java", HEAD))
                .isInstanceOfSatisfying(ToolInputException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.INVALID_PATH));
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r/x", "A.java", HEAD)).isInstanceOf(ToolInputException.class);

        server.expect(requestTo(BASE + "/repos/o/r/contents/src?ref=" + HEAD))
                .andRespond(withSuccess("[{\"name\":\"A.java\"}]", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "src", HEAD))
                .isInstanceOfSatisfying(GitHubPrException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.NOT_FOUND));
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/contents/img.png?ref=" + HEAD))
                .andRespond(withSuccess(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1}, MediaType.APPLICATION_OCTET_STREAM));
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "img.png", HEAD))
                .isInstanceOfSatisfying(GitHubPrException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.BINARY_FILE));
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/contents/big.txt?ref=" + HEAD))
                .andRespond(withSuccess(new byte[GitHubPrClient.MAX_FILE_BYTES + 1], MediaType.TEXT_PLAIN));
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "big.txt", HEAD))
                .isInstanceOfSatisfying(GitHubPrException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.FILE_TOO_LARGE));
    }

    // ------------------------------------------------------------------ errors

    private AgentErrorCode errorFor(org.springframework.test.web.client.ResponseCreator response) {
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3")).andRespond(response);
        try {
            client.getPullRequest(7L, "o/r", 3);
            throw new AssertionError("expected an error");
        } catch (GitHubPrException e) {
            assertThat(e.getMessage()).isEqualTo(e.code().name()).doesNotContain(TOKEN, "Bad credentials");
            assertThat(e.getCause()).isNull();
            return e.code();
        }
    }

    @Test
    void httpErrorsMapToStableCodesWithoutBodies() {
        String body = "{\"message\":\"Bad credentials " + TOKEN + "\"}";
        assertThat(errorFor(withResourceNotFound().body(body))).isEqualTo(AgentErrorCode.NOT_FOUND);
        assertThat(errorFor(withStatus(HttpStatus.UNAUTHORIZED).body(body))).isEqualTo(AgentErrorCode.GITHUB_ACCESS_DENIED);
        assertThat(errorFor(withStatus(HttpStatus.FORBIDDEN).body(body))).isEqualTo(AgentErrorCode.GITHUB_ACCESS_DENIED);
        assertThat(errorFor(withStatus(HttpStatus.FORBIDDEN).header("X-RateLimit-Remaining", "0")))
                .isEqualTo(AgentErrorCode.GITHUB_RATE_LIMITED);
        assertThat(errorFor(withStatus(HttpStatus.FORBIDDEN).header("Retry-After", "60")))
                .isEqualTo(AgentErrorCode.GITHUB_RATE_LIMITED);
        assertThat(errorFor(withStatus(HttpStatus.TOO_MANY_REQUESTS))).isEqualTo(AgentErrorCode.GITHUB_RATE_LIMITED);
        assertThat(errorFor(withStatus(HttpStatus.BAD_GATEWAY).body(body))).isEqualTo(AgentErrorCode.GITHUB_UNAVAILABLE);
        assertThat(errorFor(withStatus(HttpStatus.UNPROCESSABLE_CONTENT))).isEqualTo(AgentErrorCode.TOOL_FAILED);
        assertThat(errorFor(withSuccess("not json", MediaType.APPLICATION_JSON))).isEqualTo(AgentErrorCode.TOOL_FAILED);
        assertThat(errorFor(request -> {
            throw new java.io.IOException("connection reset");
        })).isEqualTo(AgentErrorCode.GITHUB_UNAVAILABLE);
    }

    @Test
    void diffAndFileErrorsAreMappedToo() {
        server.expect(requestTo(BASE + "/repos/o/r/pulls/3")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> client.getDiff(7L, "o/r", 3, 100)).isInstanceOfSatisfying(GitHubPrException.class,
                e -> assertThat(e.code()).isEqualTo(AgentErrorCode.GITHUB_UNAVAILABLE));
        server.reset();
        server.expect(requestTo(BASE + "/repos/o/r/contents/A.java?ref=" + HEAD)).andRespond(withResourceNotFound());
        assertThatThrownBy(() -> client.getFileAtCommit(7L, "o/r", "A.java", HEAD))
                .isInstanceOfSatisfying(GitHubPrException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.NOT_FOUND));
    }

    // ------------------------------------------------------------------ read-only surface and tokens

    @Test
    void publicSurfaceIsReadOnlyAndReturnsNoToken() {
        List<String> names = Arrays.stream(GitHubPrClient.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers())).map(Method::getName).sorted().toList();
        assertThat(names).containsExactly("assertSnapshot", "getDiff", "getFileAtCommit", "getPullRequest",
                "listChangedFiles");
        for (Class<?> record : GitHubPrClient.class.getDeclaredClasses()) {
            assertThat(Arrays.stream(record.getDeclaredFields()).map(f -> f.getName().toLowerCase()))
                    .as(record.getSimpleName()).noneMatch(n -> n.contains("token") || n.contains("auth"));
        }
    }

    @Test
    void tokenVaultAdapterUsesTheExistingVaultAndHidesItsErrors() {
        TokenVault vault = mock(TokenVault.class);
        when(vault.getAccessToken(7L, TokenVault.GITHUB)).thenReturn("tok");
        TokenVaultGitHubTokenSource source = new TokenVaultGitHubTokenSource(vault);
        Integer length = source.withToken(7L, String::length);
        assertThat(length).isEqualTo(3);

        when(vault.getAccessToken(8L, TokenVault.GITHUB)).thenThrow(new ApiException(HttpStatus.UNAUTHORIZED,
                "GITHUB_REAUTH_REQUIRED", "No GitHub connection found. Please log in again."));
        assertThatThrownBy(() -> source.withToken(8L, t -> t)).isInstanceOfSatisfying(GitHubPrException.class, e -> {
            assertThat(e.code()).isEqualTo(AgentErrorCode.GITHUB_REAUTH_REQUIRED);
            assertThat(e.getMessage()).isEqualTo("GITHUB_REAUTH_REQUIRED");
        });
        when(vault.getAccessToken(9L, TokenVault.GITHUB)).thenReturn(" ");
        assertThatThrownBy(() -> source.withToken(9L, t -> t)).isInstanceOf(GitHubPrException.class);
    }
}

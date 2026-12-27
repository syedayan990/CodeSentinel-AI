package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Phase J3 + J5: {@link GitHubClient#getBlobText} against {@link MockRestServiceServer} (no network): which GitHub
 * responses are retried, which fail fast, and how bytes become text.
 */
class GitHubClientBlobTest {

    private static final String API = "https://api.github.test";
    private static final String TOKEN = "gho_unit_test_token_not_real";
    private static final String BLOB_URL = API + "/repos/octo/hello/git/blobs/b1";

    private GitHubClient client;
    private MockRestServiceServer server;
    private final List<Duration> sleeps = new ArrayList<>();
    /** Moves only when the fake sleeper sleeps (nothing really waits). */
    private final GitHubRetrierTest.FakeClock clock = new GitHubRetrierTest.FakeClock();

    @BeforeEach
    void setUp() {
        TokenVault vault = mock(TokenVault.class);
        when(vault.getAccessToken(7L, TokenVault.GITHUB)).thenReturn(TOKEN);
        client = new GitHubClient(vault, API);
        RestClient production = (RestClient) ReflectionTestUtils.getField(client, "http");
        RestClient.Builder builder = production.mutate();
        server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(client, "http", builder.build());
    }

    private GitHubRetrier.Session session() {
        return new GitHubRetrier(Duration.ofSeconds(60), Duration.ofMinutes(5), 5, clock, d -> {
            sleeps.add(d);
            clock.millis.addAndGet(d.toMillis());
        }, () -> 0.0).session();
    }

    private static String blobJson(byte[] bytes) {
        return "{\"sha\":\"b1\",\"encoding\":\"base64\",\"content\":\"" + Base64.getEncoder().encodeToString(bytes)
                + "\"}";
    }

    private void blobReturns(byte[] bytes) {
        server.expect(once(), requestTo(BLOB_URL))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andRespond(withSuccess(blobJson(bytes), MediaType.APPLICATION_JSON));
    }

    private String fetch() {
        return client.getBlobText(7L, "octo/hello", "b1");
    }

    // ---------------------------------------------------------------- J3: retry or fail fast

    @Test
    void a429WithRetryAfterThenSuccessReturnsTheTextAfterWaitingAsTold() {
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "7"));
        blobReturns("class A {}".getBytes(StandardCharsets.UTF_8));

        assertThat(session().call(this::fetch)).isEqualTo("class A {}");

        assertThat(sleeps).containsExactly(Duration.ofSeconds(7));
        server.verify();
    }

    @Test
    void aRateLimit403ThenSuccessIsRetriedUntilTheReset() {
        long reset = clock.instant().plusSeconds(5).getEpochSecond();
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.FORBIDDEN)
                .header("X-RateLimit-Remaining", "0").header("X-RateLimit-Reset", String.valueOf(reset)));
        blobReturns("ok".getBytes(StandardCharsets.UTF_8));

        assertThat(session().call(this::fetch)).isEqualTo("ok");

        assertThat(sleeps).hasSize(1);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(6));      // until the reset, plus 1 s
        server.verify();
    }

    @Test
    void aPermission403FailsFastWithoutARetry() {
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> session().call(this::fetch))
                .isInstanceOf(ApiException.class)
                .isNotInstanceOf(GitHubRateLimitException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("GITHUB_FORBIDDEN");
        assertThat(sleeps).isEmpty();
        server.verify();       // exactly one request
    }

    @Test
    void a404AndA401AreNotRetried() {
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> session().call(this::fetch))
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("GITHUB_NOT_FOUND");
        server.verify();
        server.reset();

        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> session().call(this::fetch))
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("GITHUB_REAUTH_REQUIRED");
        server.verify();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void a503IsRetriedWithBackoffAndKeepsItsOldCodeAndMessage() {
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        blobReturns("ok".getBytes(StandardCharsets.UTF_8));
        assertThat(session().call(this::fetch)).isEqualTo("ok");
        assertThat(sleeps).containsExactly(Duration.ofMillis(500));

        GitHubTransientException e = new GitHubTransientException(503);
        assertThat(e.getCode()).isEqualTo("GITHUB_ERROR");
        assertThat(e.getMessage()).isEqualTo("GitHub API returned an error: 503");
    }

    @Test
    void aRetryAfterBeyondTheCapGivesTheSafeReasonAndNeverTheResponse() {
        server.expect(once(), requestTo(BLOB_URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "3600").body("{\"message\":\"secondary rate limit for gho_secret\"}"));

        assertThatThrownBy(() -> session().call(this::fetch))
                .isInstanceOf(ApiException.class)
                .hasMessageStartingWith("GitHub rate limit reached, try again after ")
                .hasMessageEndingWith(" UTC.")
                .hasMessageNotContaining("gho_");
        assertThat(sleeps).isEmpty();
    }

    @Test
    void theRateLimitKeepsTheOldCodeAndMessage() {
        GitHubRateLimitException e = new GitHubRateLimitException(Duration.ofSeconds(1), null);
        assertThat(e.getCode()).isEqualTo("GITHUB_RATE_LIMITED");
        assertThat(e.getMessage()).isEqualTo("GitHub API rate limit reached. Please try again later.");
        assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(GitHubClient.retryAfter("x")).isNull();
        assertThat(GitHubClient.resetAt("0")).isNull();
    }

    // ---------------------------------------------------------------- J5: charsets

    @Test
    void windows1252BytesBecomeTheRightText() {
        blobReturns("// café für Grüße\nclass A {}".getBytes(Charset.forName("windows-1252")));
        assertThat(fetch()).isEqualTo("// café für Grüße\nclass A {}");
    }

    @Test
    void utf16WithABomIsDecodedAndTheBomDropped() {
        byte[] text = "name: Zoë".getBytes(StandardCharsets.UTF_16LE);
        byte[] bytes = new byte[text.length + 2];
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xFE;
        System.arraycopy(text, 0, bytes, 2, text.length);
        blobReturns(bytes);
        assertThat(fetch()).isEqualTo("name: Zoë");
    }

    @Test
    void aBinaryBlobIsReportedAsBinary() {
        blobReturns(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 13});
        assertThatThrownBy(this::fetch).isInstanceOf(BinaryBlobException.class);
    }
}

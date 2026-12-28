package in.CodeSentinel.CodeSentinel_AI.github.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.github.GitHubPrException;
import in.CodeSentinel.CodeSentinel_AI.agent.github.TokenVaultGitHubTokenSource;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubRepo;
import in.CodeSentinel.CodeSentinel_AI.github.RepoAccessTokens;
import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserRepository;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase O2: GitHub App mode against a FAKE GitHub (a local HTTP server); no real GitHub call. Covers the App JWT,
 * per-purpose narrowing, caching and expiry, single-use write tokens and their revocation, the own-account rule, error
 * mapping, the installation listing, and that OAuth mode is unchanged.
 */
class GitHubAppInstallationsTest {

    static final String APP_ID = "123456";
    static final String OWNER = "octo-dev";
    static final Instant T0 = Instant.parse("2026-12-29T10:00:00Z");

    static KeyPair keys;

    /** A mutable clock the cache sees. */
    static final class MutableClock extends Clock {
        Instant now = T0;

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    record Request(String method, String path, String authorization, String body) {
    }

    HttpServer server;
    final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    final Map<String, Integer> statusFor = new ConcurrentHashMap<>();         // path -> forced status
    final Map<String, String> headerFor = new ConcurrentHashMap<>();
    String installedOn = OWNER;
    final AtomicInteger minted = new AtomicInteger();
    MutableClock clock;
    GitHubAppInstallations app;

    @BeforeEach
    void start() throws Exception {
        if (keys == null) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            keys = g.generateKeyPair();
        }
        clock = new MutableClock();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        app = new GitHubAppInstallations(true, "http://127.0.0.1:" + server.getAddress().getPort(),
                new GitHubAppJwt(keys.getPrivate(), APP_ID, clock), "https://github.com/apps/codesentinel-test/installations/new",
                clock);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Request(ex.getRequestMethod(), path, ex.getRequestHeaders().getFirst("Authorization"), body));
        Integer forced = statusFor.get(path);
        if (forced != null) {
            String h = headerFor.get(path);
            if (h != null) {
                ex.getResponseHeaders().add(h.split(":")[0], h.split(":")[1]);
            }
            send(ex, forced, "{\"message\":\"forced\",\"token\":\"ghs_SHOULD_NEVER_SURFACE\"}");
            return;
        }
        if (path.matches("/repos/[^/]+/[^/]+/installation") || path.matches("/users/[^/]+/installation")) {
            send(ex, 200, "{\"id\":42,\"account\":{\"login\":\"" + installedOn + "\",\"type\":\"User\"}}");
        } else if (path.equals("/app/installations/42/access_tokens")) {
            int n = minted.incrementAndGet();
            send(ex, 201, "{\"token\":\"ghs_test_" + n + "\",\"expires_at\":\"" + clock.instant().plus(Duration.ofHours(1)) + "\"}");
        } else if (path.equals("/installation/token")) {
            send(ex, 204, null);
        } else if (path.equals("/installation/repositories")) {
            send(ex, 200, "{\"total_count\":1,\"repositories\":[{\"id\":7,\"full_name\":\"" + OWNER
                    + "/ledger-api\",\"default_branch\":\"main\",\"private\":true}]}");
        } else {
            send(ex, 500, "{}");
        }
    }

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        if (json == null) {
            ex.sendResponseHeaders(status, -1);
            ex.close();
            return;
        }
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private List<Request> mints() {
        return requests.stream().filter(r -> r.path().endsWith("/access_tokens")).toList();
    }

    // ------------------------------------------------------------------ the App JWT

    @Test
    void theAppJwtIsRs256WithBackdatedIatShortExpAndTheAppIdAsIssuer() throws Exception {
        String jwt = new GitHubAppJwt(keys.getPrivate(), APP_ID, clock).create();
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        String header = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertThat(header).isEqualTo("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        long iat = T0.getEpochSecond() - 60;
        assertThat(claims).isEqualTo("{\"iat\":" + iat + ",\"exp\":" + (iat + 540) + ",\"iss\":\"" + APP_ID + "\"}");
        assertThat(540).isLessThanOrEqualTo(600);                                    // GitHub's 10-minute maximum
        Signature verify = Signature.getInstance("SHA256withRSA");
        verify.initVerify(keys.getPublic());
        verify.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verify.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    void pkcs1AndPkcs8KeysBothWorkAndAFailureNeverShowsTheKey() throws Exception {
        byte[] pkcs8 = keys.getPrivate().getEncoded();
        byte[] pkcs1 = innerPkcs1(pkcs8);
        assertThat(GitHubAppJwt.pkcs1ToPkcs8(pkcs1)).isEqualTo(pkcs8);
        String pem8 = pem("PRIVATE KEY", pkcs8);
        String pem1 = pem("RSA PRIVATE KEY", pkcs1);
        for (String pem : List.of(pem8, pem1, pem1.replace("\n", "\\n"))) {          // "\n" as an env var carries it
            String jwt = new GitHubAppJwt(GitHubAppJwt.parsePrivateKey(pem), APP_ID, clock).create();
            Signature verify = Signature.getInstance("SHA256withRSA");
            verify.initVerify(keys.getPublic());
            String[] p = jwt.split("\\.");
            verify.update((p[0] + "." + p[1]).getBytes(StandardCharsets.US_ASCII));
            assertThat(verify.verify(Base64.getUrlDecoder().decode(p[2]))).isTrue();
        }
        String broken = "-----BEGIN RSA PRIVATE KEY-----\nTUlJQ2RnSUJBREFOQmdrcWhraUc5dzBCQVFFRkFBU0NBbUF3Z2dKY0FnRUFBb0dCQUs=\n-----END RSA PRIVATE KEY-----";
        assertThatThrownBy(() -> GitHubAppJwt.parsePrivateKey(broken))
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("TUlJQ2RnSUJBREFO"));
        assertThatThrownBy(() -> new GitHubAppJwt(keys.getPrivate(), "not-a-number", clock))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ narrowing per purpose

    @Test
    void eachTokenIsNarrowedToOneRepositoryAndExactlyThePurposesPermissions() {
        app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.CONTENTS_READ);
        app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.PULL_REQUEST_READ);
        app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.ISSUES_WRITE);
        List<Request> m = mints();
        assertThat(m).hasSize(3);
        assertThat(m.get(0).body()).contains("\"repositories\":[\"ledger-api\"]")
                .contains("\"contents\":\"read\"").contains("\"metadata\":\"read\"")
                .doesNotContain("pull_requests").doesNotContain("issues").doesNotContain("write");
        assertThat(m.get(1).body()).contains("\"repositories\":[\"ledger-api\"]").contains("\"pull_requests\":\"read\"")
                .contains("\"contents\":\"read\"").doesNotContain("issues").doesNotContain("write");
        assertThat(m.get(2).body()).contains("\"repositories\":[\"ledger-api\"]").contains("\"issues\":\"write\"")
                .doesNotContain("contents").doesNotContain("pull_requests");
        // every App call is authenticated with a 3-part JWT, never with an installation token
        assertThat(m).allSatisfy(r -> assertThat(r.authorization()).startsWith("Bearer ").satisfies(a ->
                assertThat(a.substring(7).split("\\.")).hasSize(3)));
        // the union of all purposes is exactly the documented permission list
        java.util.Set<String> union = new java.util.TreeSet<>();
        for (RepoPurpose p : RepoPurpose.values()) {
            p.permissions().forEach((k, v) -> union.add(k + ":" + v));
        }
        assertThat(union).containsExactly("contents:read", "issues:read", "issues:write", "metadata:read", "pull_requests:read");
    }

    // ------------------------------------------------------------------ caching and expiry

    @Test
    void readTokensAreReusedUntilShortlyBeforeTheyExpireAndInstallationsForTenMinutes() {
        String first = app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.CONTENTS_READ);
        assertThat(app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.CONTENTS_READ)).isEqualTo(first);
        assertThat(mints()).hasSize(1);
        long lookups = requests.stream().filter(r -> r.path().endsWith("/installation")).count();
        assertThat(lookups).isEqualTo(1);

        clock.now = T0.plus(Duration.ofMinutes(54));                                 // 6 min before expiry: still reused
        assertThat(app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.CONTENTS_READ)).isEqualTo(first);
        clock.now = T0.plus(Duration.ofMinutes(56));                                 // inside the 5-minute margin: new
        assertThat(app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.CONTENTS_READ)).isNotEqualTo(first);
        assertThat(mints()).hasSize(2);
        assertThat(requests.stream().filter(r -> r.path().endsWith("/installation")).count())
                .as("installation looked up again after 10 minutes").isEqualTo(2);
    }

    @Test
    void writeTokensAreSingleUseAndRevokedAfterTheCall() {
        TokenVault vault = mock(TokenVault.class);
        UserRepository users = users();
        RepoAccessTokens tokens = new RepoAccessTokens(vault, app, users);
        TokenVaultGitHubTokenSource source = new TokenVaultGitHubTokenSource(vault, tokens);

        List<String> seen = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            source.withRepoToken(1L, OWNER + "/ledger-api", RepoPurpose.ISSUES_WRITE, t -> seen.add(t));
        }
        assertThat(seen).hasSize(2).doesNotHaveDuplicates();                     // never cached
        List<Request> revokes = requests.stream().filter(r -> r.path().equals("/installation/token")).toList();
        assertThat(revokes).extracting(Request::method).containsOnly("DELETE");
        assertThat(revokes).extracting(Request::authorization).containsExactly("Bearer " + seen.get(0), "Bearer " + seen.get(1));
        // read tokens are not revoked (they are reused)
        source.withRepoToken(1L, OWNER + "/ledger-api", RepoPurpose.PULL_REQUEST_READ, t -> t);
        assertThat(requests.stream().filter(r -> r.path().equals("/installation/token")).count()).isEqualTo(2);
        verify(vault, never()).getAccessToken(1L, TokenVault.GITHUB);           // App mode never reads the OAuth token
    }

    // ------------------------------------------------------------------ the own-account rule and missing installations

    @Test
    void onlyAnInstallationOnTheUsersOwnAccountCanBeUsed() {
        installedOn = "someone-else";
        assertThatThrownBy(() -> app.token("someone-else/repo", OWNER, RepoPurpose.CONTENTS_READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_APP_NOT_INSTALLED"));
        assertThat(mints()).isEmpty();                                            // no token was minted
        installedOn = "an-organisation";
        assertThatThrownBy(() -> app.token("an-organisation/repo", OWNER, RepoPurpose.CONTENTS_READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_APP_NOT_INSTALLED"));
        assertThat(mints()).isEmpty();
    }

    @Test
    void githubErrorsBecomeFixedCodesAndNeverCarryTheResponseBody() {
        statusFor.put("/repos/" + OWNER + "/missing/installation", 404);
        assertThatThrownBy(() -> app.token(OWNER + "/missing", OWNER, RepoPurpose.CONTENTS_READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_APP_NOT_INSTALLED"));
        statusFor.put("/repos/" + OWNER + "/badjwt/installation", 401);
        assertThatThrownBy(() -> app.token(OWNER + "/badjwt", OWNER, RepoPurpose.CONTENTS_READ))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_APP_MISCONFIGURED"));
        statusFor.put("/app/installations/42/access_tokens", 422);
        assertThatThrownBy(() -> app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.ISSUES_WRITE))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("GITHUB_APP_PERMISSION_MISSING");
                    assertThat(e.getMessage()).doesNotContain("ghs_SHOULD_NEVER_SURFACE");
                });
        statusFor.put("/app/installations/42/access_tokens", 403);
        assertThatThrownBy(() -> app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.ISSUES_WRITE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_APP_PERMISSION_MISSING"));
        headerFor.put("/app/installations/42/access_tokens", "X-RateLimit-Remaining:0");
        assertThatThrownBy(() -> app.token(OWNER + "/ledger-api", OWNER, RepoPurpose.ISSUES_WRITE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_RATE_LIMITED"));
    }

    @Test
    void theAgentSeesAClearCodeWhenTheAppIsNotInstalled() {
        statusFor.put("/repos/" + OWNER + "/missing/installation", 404);
        TokenVaultGitHubTokenSource source = new TokenVaultGitHubTokenSource(mock(TokenVault.class),
                new RepoAccessTokens(mock(TokenVault.class), app, users()));
        assertThatThrownBy(() -> source.withRepoToken(1L, OWNER + "/missing", RepoPurpose.PULL_REQUEST_READ, t -> t))
                .isInstanceOfSatisfying(GitHubPrException.class,
                        e -> assertThat(e.code()).isEqualTo(AgentErrorCode.GITHUB_APP_NOT_INSTALLED));
    }

    // ------------------------------------------------------------------ the connect dialog's list

    @Test
    void theRepositoryListComesFromTheUsersOwnInstallationWithAMetadataOnlyTokenThatIsRevoked() {
        List<GitHubRepo> repos = app.repositories(OWNER, 1);
        assertThat(repos).extracting(GitHubRepo::fullName).containsExactly(OWNER + "/ledger-api");
        assertThat(mints()).singleElement().satisfies(r -> assertThat(r.body())
                .isEqualTo("{\"permissions\":{\"metadata\":\"read\"}}"));
        assertThat(requests.stream().filter(r -> r.path().equals("/installation/token")).count()).isEqualTo(1);
        installedOn = "someone-else";
        assertThat(app.repositories(OWNER, 1)).isEmpty();                        // not the user's: nothing listed
        statusFor.put("/users/" + OWNER + "/installation", 404);
        assertThat(app.repositories(OWNER, 1)).isEmpty();                        // not installed: empty, not an error
    }

    // ------------------------------------------------------------------ OAuth mode is unchanged

    @Test
    void oauthModeUsesTheStoredOAuthTokenExactlyAsBefore() {
        TokenVault vault = mock(TokenVault.class);
        when(vault.getAccessToken(1L, TokenVault.GITHUB)).thenReturn("gho_oauth_token");
        GitHubAppInstallations oauth = new GitHubAppInstallations(false, "http://127.0.0.1:1", null, "", clock);
        RepoAccessTokens tokens = new RepoAccessTokens(vault, oauth, users());
        assertThat(tokens.appMode()).isFalse();
        for (RepoPurpose p : RepoPurpose.values()) {
            assertThat(tokens.token(1L, OWNER + "/ledger-api", p)).isEqualTo("gho_oauth_token");
        }
        TokenVaultGitHubTokenSource source = new TokenVaultGitHubTokenSource(vault, tokens);
        String used = source.<String>withRepoToken(1L, OWNER + "/ledger-api", RepoPurpose.ISSUES_WRITE, t -> t);
        assertThat(used).isEqualTo("gho_oauth_token");
        assertThat(requests).isEmpty();                                           // no App call at all
        assertThat(new GitHubAppController(oauth).info()).isEqualTo(new GitHubAppController.GitHubAppInfo("oauth", ""));
        assertThat(new GitHubAppController(app).info().installUrl()).startsWith("https://github.com/apps/");
        assertThat(GitHubAuthMode.parse(null)).isEqualTo(GitHubAuthMode.OAUTH);
        assertThat(GitHubAuthMode.parse("App")).isEqualTo(GitHubAuthMode.APP);
        assertThatThrownBy(() -> GitHubAuthMode.parse("github-app")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFailedRevocationIsLoggedWithoutTheToken() {
        statusFor.put("/installation/token", 500);
        Logger logger = (Logger) LoggerFactory.getLogger(GitHubAppInstallations.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            app.revoke("ghs_secret_value_123");
            assertThat(logs.list).isNotEmpty().allSatisfy(e -> assertThat(e.getFormattedMessage())
                    .doesNotContain("ghs_secret_value_123"));
        } finally {
            logger.detachAppender(logs);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static UserRepository users() {
        UserRepository users = mock(UserRepository.class);
        User u = new User(4242L);
        u.updateProfile(OWNER, "Octo Dev", null, null);
        when(users.findById(1L)).thenReturn(Optional.of(u));
        return users;
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    /** The PKCS#1 key inside a PKCS#8 PrivateKeyInfo (the last OCTET STRING of the outer SEQUENCE). */
    private static byte[] innerPkcs1(byte[] pkcs8) {
        int i = 1;
        i += lengthBytes(pkcs8, i);                                                // outer SEQUENCE header
        i += 3;                                                                    // INTEGER 0
        i += 2 + pkcs8[i + 1];                                                     // AlgorithmIdentifier (short form)
        int tag = i;                                                               // OCTET STRING
        int len = length(pkcs8, tag + 1);
        int start = tag + 1 + lengthBytes(pkcs8, tag + 1);
        return java.util.Arrays.copyOfRange(pkcs8, start, start + len);
    }

    private static int lengthBytes(byte[] der, int at) {
        int first = der[at] & 0xff;
        return first < 0x80 ? 1 : 1 + (first & 0x7f);
    }

    private static int length(byte[] der, int at) {
        int first = der[at] & 0xff;
        if (first < 0x80) {
            return first;
        }
        int n = first & 0x7f;
        int len = 0;
        for (int k = 1; k <= n; k++) {
            len = (len << 8) | (der[at + k] & 0xff);
        }
        return len;
    }
}

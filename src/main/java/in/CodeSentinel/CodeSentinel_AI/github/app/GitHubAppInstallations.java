package in.CodeSentinel.CodeSentinel_AI.github.app;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase O2: GitHub App mode ({@code codesentinel.github.auth-mode=app}). Repository access then uses short-lived
 * INSTALLATION tokens instead of the user's OAuth token; sign-in itself stays GitHub OAuth (identity only).
 *
 * <ul>
 *   <li>The installation of a repository is looked up with the App JWT ({@code GET /repos/{o}/{r}/installation}) and
 *       cached in memory for {@link #INSTALLATION_TTL}. It is accepted ONLY when it is installed on the signed-in
 *       user's own GitHub account: an installation token is not limited by the user's access, so without this check
 *       any user could reach a repository someone else installed the App on. Organisation installations are refused
 *       for now (verifying membership needs a user-to-server token); see {@code docs/github-app.md}.</li>
 *   <li>Every token is narrowed to ONE repository and to the {@link RepoPurpose}'s permissions
 *       ({@code POST /app/installations/{id}/access_tokens}). Read tokens are cached in memory (never Redis or the
 *       database) until {@link #TOKEN_MARGIN} before they expire; write tokens are minted per call, never cached, and
 *       revoked right after it ({@code DELETE /installation/token}).</li>
 *   <li>Nothing here logs or returns a private key, a JWT or a token in a message.</li>
 * </ul>
 * In OAuth mode (the default) this bean is inert and nothing changes.
 */
@Component
public class GitHubAppInstallations {

    private static final Logger log = LoggerFactory.getLogger(GitHubAppInstallations.class);

    static final Duration INSTALLATION_TTL = Duration.ofMinutes(10);
    static final Duration TOKEN_MARGIN = Duration.ofMinutes(5);
    static final int MAX_CACHED = 500;

    public static final String NOT_INSTALLED = "GITHUB_APP_NOT_INSTALLED";

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Account(String login, String type) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record InstallationDto(long id, Account account) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TokenDto(String token, @JsonProperty("expires_at") String expiresAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record RepositoriesDto(@JsonProperty("total_count") int totalCount, List<GitHubRepo> repositories) {
    }

    private record CachedInstallation(long id, String accountLogin, Instant cachedAt) {
    }

    private record CachedToken(String token, Instant expiresAt) {
    }

    private final boolean appMode;
    private final String installUrl;
    private final GitHubAppJwt jwt;
    private final RestClient http;
    private final Clock clock;
    private final Map<String, CachedInstallation> installations = new ConcurrentHashMap<>();
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

    @Autowired
    public GitHubAppInstallations(@Value("${codesentinel.github.auth-mode:oauth}") String authMode,
                                  @Value("${app.github.api-url}") String apiUrl,
                                  @Value("${codesentinel.github.app.id:}") String appId,
                                  @Value("${codesentinel.github.app.private-key:}") String privateKey,
                                  @Value("${codesentinel.github.app.private-key-path:}") String privateKeyPath,
                                  @Value("${codesentinel.github.app.install-url:}") String installUrl) {
        this(GitHubAuthMode.parse(authMode) == GitHubAuthMode.APP, apiUrl,
                GitHubAuthMode.parse(authMode) == GitHubAuthMode.APP ? jwt(appId, privateKey, privateKeyPath) : null,
                installUrl, Clock.systemUTC());
    }

    /** Tests: a fake GitHub at {@code apiUrl}, a test key, a fixed clock. */
    GitHubAppInstallations(boolean appMode, String apiUrl, GitHubAppJwt jwt, String installUrl, Clock clock) {
        this.appMode = appMode;
        this.installUrl = installUrl == null ? "" : installUrl.strip();
        this.jwt = jwt;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.http = RestClient.builder()
                .baseUrl(apiUrl)
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader(HttpHeaders.USER_AGENT, "codesentinel")
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {
                    throw mapError(response.getStatusCode().value(), response.getHeaders());
                })
                .build();
        if (appMode && jwt == null) {
            throw new IllegalStateException("GitHub App mode needs codesentinel.github.app.id and a private key");
        }
    }

    private static GitHubAppJwt jwt(String appId, String privateKey, String privateKeyPath) {
        String pem = privateKey;
        if ((pem == null || pem.isBlank()) && privateKeyPath != null && !privateKeyPath.isBlank()) {
            try {
                pem = Files.readString(Path.of(privateKeyPath.strip()));
            } catch (IOException e) {
                throw new IllegalStateException("GitHub App mode: the private key file could not be read");
            }
        }
        if (appId == null || appId.isBlank() || pem == null || pem.isBlank()) {
            throw new IllegalStateException("GitHub App mode needs GITHUB_APP_ID and GITHUB_APP_PRIVATE_KEY "
                    + "(or GITHUB_APP_PRIVATE_KEY_PATH)");
        }
        return new GitHubAppJwt(GitHubAppJwt.parsePrivateKey(pem), appId.strip(), Clock.systemUTC());
    }

    public boolean appMode() {
        return appMode;
    }

    /** Where a user installs the App (from configuration; empty when not configured). */
    public String installUrl() {
        return installUrl;
    }

    /**
     * An installation token for {@code fullName}, narrowed to that repository and to {@code purpose}'s permissions.
     *
     * @param userLogin the signed-in user's GitHub login: the installation must be on this account
     */
    public String token(String fullName, String userLogin, RepoPurpose purpose) {
        requireAppMode();
        String[] p = split(fullName);
        long installation = installationFor(fullName, userLogin);
        String key = installation + "|" + p[1].toLowerCase(Locale.ROOT) + "|" + purpose.name();
        if (purpose.cacheable()) {
            CachedToken cached = tokens.get(key);
            if (cached != null && clock.instant().isBefore(cached.expiresAt().minus(TOKEN_MARGIN))) {
                return cached.token();
            }
        }
        TokenDto minted = mint(installation, Map.of("repositories", List.of(p[1]), "permissions", purpose.permissions()));
        if (purpose.cacheable()) {
            trim(tokens);
            tokens.put(key, new CachedToken(minted.token(), expiry(minted)));
        }
        return minted.token();
    }

    /** Revokes an installation token (used after a write). Failures are logged by type only and ignored. */
    public void revoke(String token) {
        if (!appMode || token == null || token.isBlank()) {
            return;
        }
        try {
            http.delete().uri("/installation/token").headers(h -> h.setBearerAuth(token)).retrieve().toBodilessEntity();
        } catch (RuntimeException e) {
            log.warn("Installation token could not be revoked errorType={}; it expires within the hour",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * The repositories of the App installation on the user's own account ({@code GET /installation/repositories}),
     * one page of up to 50. Empty when the App is not installed there.
     */
    public List<GitHubRepo> repositories(String userLogin, int page) {
        requireAppMode();
        String login = requireLogin(userLogin);
        InstallationDto installation;
        try {
            installation = http.get().uri("/users/{login}/installation", login)
                    .headers(h -> h.setBearerAuth(jwt.create())).retrieve().body(InstallationDto.class);
        } catch (ApiException e) {
            if (NOT_INSTALLED.equals(e.getCode())) {
                return List.of();
            }
            throw e;
        }
        if (installation == null || !ownedBy(installation, login)) {
            return List.of();
        }
        TokenDto listing = mint(installation.id(), Map.of("permissions", Map.of("metadata", "read")));
        try {
            RepositoriesDto repos = http.get()
                    .uri(u -> u.path("/installation/repositories").queryParam("per_page", 50).queryParam("page", page).build())
                    .headers(h -> h.setBearerAuth(listing.token())).retrieve().body(RepositoriesDto.class);
            return repos == null || repos.repositories() == null ? List.of() : repos.repositories();
        } finally {
            revoke(listing.token());
        }
    }

    long installationFor(String fullName, String userLogin) {
        String login = requireLogin(userLogin);
        String[] p = split(fullName);
        String key = (p[0] + "/" + p[1]).toLowerCase(Locale.ROOT);
        CachedInstallation cached = installations.get(key);
        if (cached == null || clock.instant().isAfter(cached.cachedAt().plus(INSTALLATION_TTL))) {
            InstallationDto dto = http.get().uri("/repos/{owner}/{repo}/installation", p[0], p[1])
                    .headers(h -> h.setBearerAuth(jwt.create())).retrieve().body(InstallationDto.class);
            if (dto == null || dto.account() == null || dto.account().login() == null) {
                throw notInstalled();
            }
            cached = new CachedInstallation(dto.id(), dto.account().login(), clock.instant());
            trim(installations);
            installations.put(key, cached);
        }
        if (!cached.accountLogin().equalsIgnoreCase(login)) {
            // installed, but on someone else's account (or an organisation): not usable for this user
            throw notInstalled();
        }
        return cached.id();
    }

    private TokenDto mint(long installation, Map<String, Object> body) {
        TokenDto dto = http.post().uri("/app/installations/{id}/access_tokens", installation)
                .headers(h -> h.setBearerAuth(jwt.create()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(TokenDto.class);
        if (dto == null || dto.token() == null || dto.token().isBlank()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "GITHUB_UNEXPECTED_RESPONSE",
                    "GitHub returned no installation token.");
        }
        return dto;
    }

    private Instant expiry(TokenDto dto) {
        try {
            return Instant.parse(dto.expiresAt());
        } catch (RuntimeException e) {
            return clock.instant().plus(TOKEN_MARGIN);           // unknown expiry: effectively not reused
        }
    }

    private static boolean ownedBy(InstallationDto dto, String login) {
        return dto.account() != null && dto.account().login() != null && dto.account().login().equalsIgnoreCase(login);
    }

    private static void trim(Map<String, ?> cache) {
        if (cache.size() >= MAX_CACHED) {
            cache.clear();
        }
    }

    private void requireAppMode() {
        if (!appMode) {
            throw new IllegalStateException("not in GitHub App mode");
        }
    }

    private static String requireLogin(String login) {
        if (login == null || login.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "GITHUB_REAUTH_REQUIRED",
                    "Your GitHub account is unknown. Please sign in with GitHub again.");
        }
        return login.strip();
    }

    private static String[] split(String fullName) {
        String[] p = fullName == null ? new String[0] : fullName.split("/", -1);
        if (p.length != 2 || p[0].isBlank() || p[1].isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REPOSITORY", "A valid repository name is required.");
        }
        return p;
    }

    static ApiException notInstalled() {
        return new ApiException(HttpStatus.CONFLICT, NOT_INSTALLED,
                "The CodeSentinel GitHub App is not installed for this repository on your account. Install it, then try again.");
    }

    /** GitHub's answer to an App call, as a fixed code; never the response body (it could echo a token). */
    static ApiException mapError(int status, HttpHeaders headers) {
        if (status == 404) {
            return notInstalled();
        }
        if (status == 401) {
            return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GITHUB_APP_MISCONFIGURED",
                    "GitHub rejected the CodeSentinel GitHub App's credentials. Ask the administrator to check the App ID "
                            + "and private key.");
        }
        if ((status == 403 || status == 429) && ("0".equals(headers.getFirst("X-RateLimit-Remaining"))
                || headers.getFirst("Retry-After") != null)) {
            return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED",
                    "GitHub's rate limit was reached. Please try again later.");
        }
        if (status == 403 || status == 422) {
            return new ApiException(HttpStatus.FORBIDDEN, "GITHUB_APP_PERMISSION_MISSING",
                    "The GitHub App installation does not grant the permission this needs. Update the App's permissions "
                            + "or the installation's repository access.");
        }
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GITHUB_UNAVAILABLE",
                "GitHub could not be reached. Please try again later.");
    }

}

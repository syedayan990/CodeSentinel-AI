
package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

@Component
public class GitHubClient {

    private final RestClient http;
    private final TokenVault tokenVault;
    /** Phase O2: which token a repository call uses (OAuth or GitHub App); null = OAuth (tests). */
    private final RepoAccessTokens repoTokens;

    /** OAuth only, as before Phase O (unit tests). */
    public GitHubClient(TokenVault tokenVault, String baseUrl) {
        this(tokenVault, baseUrl, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitHubClient(
            TokenVault tokenVault,
            @Value("${app.github.api-url}") String baseUrl,
            RepoAccessTokens repoTokens
    ) {
        this.tokenVault = tokenVault;
        this.repoTokens = repoTokens;

        SimpleClientHttpRequestFactory factory =
                new SimpleClientHttpRequestFactory();

        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));

        this.http = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)

                .defaultHeader(
                        HttpHeaders.ACCEPT,
                        "application/vnd.github+json"
                )

                .defaultHeader(
                        "X-GitHub-Api-Version",
                        "2022-11-28"
                )

                .defaultHeader(
                        HttpHeaders.USER_AGENT,
                        "codesentinel"
                )

                .defaultStatusHandler(
                        HttpStatusCode::isError,
                        (request, response) -> {
                            throw mapError(
                                    response.getStatusCode(),
                                    response.getHeaders()
                            );
                        }
                )

                .build();
    }

    // ==========================================
    // EXISTING METHOD 1: List public repositories
    // ==========================================

    public List<GitHubRepo> listMyRepos(Long userId, int page) {

        if (page < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAGE",
                    "Page number must be at least 1."
            );
        }

        // Phase O2: in GitHub App mode the choice is the App installation on the user's own account
        if (repoTokens != null && repoTokens.appMode()) {
            return repoTokens.installedRepositories(userId, page);
        }

        String accessToken = tokenVault.getAccessToken(
                userId,
                TokenVault.GITHUB
        );

        // Private repositories are listed only when the person granted GitHub's "repo" scope (an OAuth App has
        // no narrower private-read scope). Otherwise only public repositories, as before.
        String visibility = canReadPrivateRepos(userId) ? "all" : "public";

        List<GitHubRepo> repos = http.get()

                .uri(uri -> uri
                        .path("/user/repos")
                        .queryParam("visibility", visibility)
                        .queryParam("per_page", 50)
                        .queryParam("page", page)
                        .queryParam("sort", "updated")
                        .build()
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(
                        new ParameterizedTypeReference<List<GitHubRepo>>() {
                        }
                );

        return repos != null ? repos : List.of();
    }

    /** True when the stored GitHub token carries the "repo" scope, which GitHub requires for private repositories. */
    public boolean canReadPrivateRepos(Long userId) {
        // Phase O2: in App mode private access is what the installation grants, repository by repository
        if (repoTokens != null && repoTokens.appMode()) {
            return true;
        }
        return tokenVault.getScopes(userId, TokenVault.GITHUB).contains("repo");
    }

    /** Phase O2: the token for one repository call: the user's OAuth token, or a narrowed installation token. */
    private String repoToken(Long userId, String fullName) {
        if (repoTokens == null) {
            return tokenVault.getAccessToken(userId, TokenVault.GITHUB);
        }
        return repoTokens.token(userId, fullName, in.CodeSentinel.CodeSentinel_AI.github.app.RepoPurpose.CONTENTS_READ);
    }

    // ==========================================
    // EXISTING METHOD 2: Get a specific repository
    // ==========================================

    public GitHubRepo getRepo(
            Long userId,
            String owner,
            String name
    ) {

        if (owner == null || owner.isBlank()
                || name == null || name.isBlank()
                || owner.contains("/") || name.contains("/")) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REPOSITORY",
                    "A valid repository owner and name are required."
            );
        }

        String accessToken = repoToken(userId, owner + "/" + name);   // Phase O2

        return http.get()

                .uri(
                        "/repos/{owner}/{repo}",
                        owner,
                        name
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(GitHubRepo.class);
    }

    // ==========================================
    // NEW METHOD 1: Get latest branch commit SHA
    // ==========================================

    public String getBranchHeadSha(
            Long userId,
            String fullName,
            String branch
    ) {

        String[] p = splitFullName(fullName);

        if (branch == null || branch.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_BRANCH",
                    "A valid branch name is required."
            );
        }

        String accessToken = repoToken(userId, fullName);   // Phase O2

        GitHubCommit commit = http.get()

                .uri(
                        "/repos/{owner}/{repo}/commits/{branch}",
                        p[0],
                        p[1],
                        branch
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(GitHubCommit.class);

        if (commit == null || commit.sha() == null) {
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "GITHUB_ERROR",
                    "Could not resolve branch head"
            );
        }

        return commit.sha();
    }

    // ==========================================
    // NEW METHOD 2: Get recursive Git tree
    // ==========================================

    public GitHubTree getTree(
            Long userId,
            String fullName,
            String commitSha
    ) {

        String[] p = splitFullName(fullName);

        if (commitSha == null || commitSha.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_COMMIT_SHA",
                    "A valid commit SHA is required."
            );
        }

        String accessToken = repoToken(userId, fullName);   // Phase O2

        GitHubTree tree = http.get()

                .uri(uri -> uri
                        .path("/repos/{owner}/{repo}/git/trees/{sha}")
                        .queryParam("recursive", "1")
                        .build(
                                p[0],
                                p[1],
                                commitSha
                        )
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(GitHubTree.class);

        if (tree == null) {
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "GITHUB_ERROR",
                    "GitHub returned an empty tree response."
            );
        }

        return tree;
    }

    // ==========================================
    // NEW METHOD 3: Fetch and decode file content
    // ==========================================

    /**
     * The blob as text ({@link BlobDecoder}). The token is resolved from {@link TokenVault} by the explicit
     * {@code userId} (no SecurityContext), so this is safe on indexing worker threads; the token is never logged.
     *
     * @throws BinaryBlobException when the blob's bytes are binary
     */
    public String getBlobText(
            Long userId,
            String fullName,
            String blobSha
    ) {

        String[] p = splitFullName(fullName);

        if (blobSha == null || blobSha.isBlank()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_BLOB_SHA",
                    "A valid blob SHA is required."
            );
        }

        String accessToken = repoToken(userId, fullName);   // Phase O2

        GitHubBlob blob = http.get()

                .uri(
                        "/repos/{owner}/{repo}/git/blobs/{sha}",
                        p[0],
                        p[1],
                        blobSha
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(GitHubBlob.class);

        if (blob == null
                || blob.content() == null
                || !"base64".equals(blob.encoding())) {

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "GITHUB_ERROR",
                    "Unexpected blob format"
            );
        }

        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder()
                    .decode(blob.content());

        } catch (IllegalArgumentException e) {
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "GITHUB_ERROR",
                    "Could not decode GitHub blob content."
            );
        }

        // Phase J5: BOM / strict UTF-8 / windows-1252; binary bytes throw BinaryBlobException (the file is skipped)
        return BlobDecoder.decode(bytes);
    }

    // ==========================================
    // Part 11: Compare two commits (changed files)
    // ==========================================

    private static final java.util.regex.Pattern COMMIT_SHA =
            java.util.regex.Pattern.compile("^[0-9a-fA-F]{7,40}$");

    /**
     * Files changed between {@code baseSha} and {@code headSha}. Both must be commit SHAs (no branch names), so the
     * diff always describes exactly the commits that were indexed and the commit about to be indexed.
     */
    public GitHubCompare compareCommits(
            Long userId,
            String fullName,
            String baseSha,
            String headSha
    ) {

        String[] p = splitFullName(fullName);

        if (baseSha == null || headSha == null
                || !COMMIT_SHA.matcher(baseSha).matches()
                || !COMMIT_SHA.matcher(headSha).matches()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_COMMIT_SHA",
                    "Valid commit SHAs are required."
            );
        }

        String accessToken = repoToken(userId, fullName);   // Phase O2

        GitHubCompare compare = http.get()

                .uri(
                        "/repos/{owner}/{repo}/compare/{base}...{head}",
                        p[0],
                        p[1],
                        baseSha,
                        headSha
                )

                .headers(headers ->
                        headers.setBearerAuth(accessToken)
                )

                .retrieve()

                .body(GitHubCompare.class);

        // Every field GitHub always sends must be present; anything else is a malformed response.
        if (compare == null
                || compare.status() == null
                || compare.status().isBlank()
                || compare.aheadBy() == null
                || compare.behindBy() == null
                || compare.totalCommits() == null) {
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "GITHUB_ERROR",
                    "Could not compare commits"
            );
        }

        return compare;
    }

    // ==========================================
    // HELPER: Validate owner/repository name
    // ==========================================

    private static String[] splitFullName(String fullName) {

        if (fullName == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REPO_NAME",
                    "Invalid repository name."
            );
        }

        String[] parts = fullName.split("/", -1);

        if (parts.length != 2
                || parts[0].isBlank()
                || parts[1].isBlank()
                || ".".equals(parts[0])
                || "..".equals(parts[0])
                || ".".equals(parts[1])
                || "..".equals(parts[1])) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REPO_NAME",
                    "Invalid repository name."
            );
        }

        return parts;
    }

    /** {@code Retry-After} in seconds (GitHub sends seconds); anything else is ignored. */
    static Duration retryAfter(String header) {
        if (header == null) {
            return null;
        }
        try {
            long s = Long.parseLong(header.trim());
            return s >= 0 ? Duration.ofSeconds(s) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {@code X-RateLimit-Reset}: epoch seconds when the primary limit resets. */
    static java.time.Instant resetAt(String header) {
        if (header == null) {
            return null;
        }
        try {
            long s = Long.parseLong(header.trim());
            return s > 0 ? java.time.Instant.ofEpochSecond(s) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ==========================================
    // EXISTING ERROR HANDLER: Map GitHub errors
    // ==========================================

    private static ApiException mapError(
            HttpStatusCode status,
            HttpHeaders headers
    ) {

        int code = status.value();

        if (code == 401) {
            return new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "GITHUB_REAUTH_REQUIRED",
                    "GitHub rejected the stored token. Please log in again."
            );
        }

        if (code == 404) {
            return new ApiException(
                    HttpStatus.NOT_FOUND,
                    "GITHUB_NOT_FOUND",
                    "Repository not found or not accessible with current permissions."
            );
        }

        boolean primaryRateLimit =
                "0".equals(
                        headers.getFirst("X-RateLimit-Remaining")
                );

        boolean retryAfterPresent =
                headers.getFirst("Retry-After") != null;

        if (code == 429
                || (code == 403
                && (primaryRateLimit || retryAfterPresent))) {

            // Phase J: same code and message, plus GitHub's wait hint for GitHubRetrier
            return new GitHubRateLimitException(
                    retryAfter(headers.getFirst("Retry-After")),
                    resetAt(headers.getFirst("X-RateLimit-Reset"))
            );
        }

        if (code == 502 || code == 503 || code == 504) {
            return new GitHubTransientException(code);
        }

        if (code == 403) {
            return new ApiException(
                    HttpStatus.FORBIDDEN,
                    "GITHUB_FORBIDDEN",
                    "GitHub denied access to this resource."
            );
        }

        return new ApiException(
                HttpStatus.BAD_GATEWAY,
                "GITHUB_ERROR",
                "GitHub API returned an error: " + code
        );
    }
}

package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentGuards;
import io.github.syedayan990.codesentinel.agent.github.GitHubPrException;
import io.github.syedayan990.codesentinel.agent.github.GitHubTokenSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The only component allowed to write GitHub issues and pull-request comments.
 *
 * <p>It is used by OutboxWorker for approved actions and by ApprovalService
 * for checking the stored token's granted scopes.
 *
 * <p>GitHub tokens are obtained through GitHubTokenSource and exist only
 * inside the request callback. Raw HTTP response bodies, headers,
 * tokens and exception causes are never exposed through application errors.
 */
@Component
public class GitHubActionClient {

    /**
     * Maximum pages inspected during retry-time marker reconciliation.
     */
    static final int MARKER_SEARCH_PAGES = 3;

    static final int PER_PAGE = 100;

    private static final int MAX_EXTERNAL_ID_LENGTH = 50;
    private static final int MAX_EXTERNAL_URL_LENGTH = 500;
    private static final int MAX_TITLE_LENGTH = 256;
    private static final int MAX_BODY_LENGTH = 10_000;

    private static final String API_VERSION = "2022-11-28";

    public record Created(String id, String url) {
    }

    /**
     * GitHub JSON response.
     * <p>
     * Uses Jackson 3 annotations, matching Spring Boot 4.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ItemDto(
            Long id,
            Integer number,
            @JsonProperty("html_url") String htmlUrl,
            String body,
            @JsonProperty("pull_request") Object pullRequest
    ) {
    }

    private final RestClient http;
    private final GitHubTokenSource tokens;
    private final String baseUrl;

    // ------------------------------------------------------------------
    // Construction
    // ------------------------------------------------------------------

    @Autowired
    public GitHubActionClient(
            GitHubTokenSource tokens,
            @Value("${app.github.api-url}") String baseUrl
    ) {

        this(
                tokens,
                baseUrl,
                RestClient.builder().requestFactory(timeouts())
        );
    }

    GitHubActionClient(
            GitHubTokenSource tokens,
            String baseUrl,
            RestClient.Builder builder
    ) {

        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").strip();

        if (this.baseUrl.isBlank()) {
            throw new IllegalArgumentException("GitHub API URL is required");
        }

        Objects.requireNonNull(builder, "builder");

        this.http = builder
                .defaultHeader(
                        HttpHeaders.ACCEPT,
                        "application/vnd.github+json"
                )
                .defaultHeader(
                        "X-GitHub-Api-Version",
                        API_VERSION
                )
                .defaultHeader(
                        HttpHeaders.USER_AGENT,
                        "codesentinel"
                )
                .defaultStatusHandler(
                        HttpStatusCode::isError,
                        (request, response) -> {
                            throw map(
                                    response.getStatusCode(),
                                    response.getHeaders()
                            );
                        }
                )
                .build();
    }

    private static SimpleClientHttpRequestFactory timeouts() {

        SimpleClientHttpRequestFactory factory =
                new SimpleClientHttpRequestFactory();

        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(20));

        return factory;
    }

    // ------------------------------------------------------------------
    // OAuth scopes (read-only)
    // ------------------------------------------------------------------

    /**
     * Reads the OAuth scopes GitHub reports for the stored token.
     */
    public Set<String> grantedScopes(long userId) {

        requireUserId(userId);

        URI requestUri = UriComponentsBuilder
                .fromUriString(baseUrl)
                .pathSegment("user")
                .build()
                .encode()
                .toUri();

        ResponseEntity<Void> response = call(() ->
                tokens.withToken(
                        userId,
                        token -> http.get()
                                .uri(requestUri)
                                .headers(headers -> headers.setBearerAuth(token))
                                .retrieve()
                                .toBodilessEntity()
                )
        );

        if (response == null) {
            throw new GitHubActionException(
                    ActionErrorCode.GITHUB_UNEXPECTED_RESPONSE,
                    false
            );
        }

        return parseScopes(
                response.getHeaders().getFirst("X-OAuth-Scopes")
        );
    }

    static Set<String> parseScopes(String header) {

        if (header == null || header.isBlank()) {
            return Set.of();
        }

        return Arrays.stream(header.split("[,\\s]+"))
                .filter(scope -> !scope.isBlank())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Required GitHub scope for a repository write.
     */
    public static String requiredScope(boolean privateRepo) {
        return privateRepo ? "repo" : "public_repo";
    }

    /**
     * The repo scope also grants write access to public repositories.
     */
    public static boolean canWrite(
            Set<String> granted,
            boolean privateRepo
    ) {

        if (granted == null || granted.isEmpty()) {
            return false;
        }

        return granted.contains("repo")
                || (!privateRepo && granted.contains("public_repo"));
    }

    // ------------------------------------------------------------------
    // GitHub writes
    // ------------------------------------------------------------------

    /**
     * Creates a GitHub issue.
     * <p>
     * This method must only be called by OutboxWorker after approval.
     */
    public Created createIssue(
            long userId,
            String fullName,
            String title,
            String body
    ) {

        requireUserId(userId);
        requireText(title, "title", MAX_TITLE_LENGTH);
        requireText(body, "body", MAX_BODY_LENGTH);

        URI requestUri = uri(fullName, "issues");

        ItemDto dto = call(() ->
                tokens.withRepoToken(
                        userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.ISSUES_WRITE,
                        token -> http.post()
                                .uri(requestUri)
                                .headers(headers -> headers.setBearerAuth(token))
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(Map.of(
                                        "title", title,
                                        "body", body
                                ))
                                .retrieve()
                                .body(ItemDto.class)
                )
        );

        if (dto == null
                || dto.number() == null
                || dto.number() < 1
                || dto.htmlUrl() == null) {

            throw unexpectedResponse();
        }

        return created(
                String.valueOf(dto.number()),
                dto.htmlUrl()
        );
    }

    /**
     * Creates a normal conversation comment on a pull request.
     * <p>
     * GitHub treats pull requests as issues for this comments endpoint.
     */
    public Created commentOnPullRequest(
            long userId,
            String fullName,
            int prNumber,
            String body
    ) {

        requireUserId(userId);
        requireText(body, "body", MAX_BODY_LENGTH);

        int safePrNumber = positive(prNumber);

        URI requestUri = uri(
                fullName,
                "issues",
                String.valueOf(safePrNumber),
                "comments"
        );

        ItemDto dto = call(() ->
                tokens.withRepoToken(
                        userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.ISSUES_WRITE,
                        token -> http.post()
                                .uri(requestUri)
                                .headers(headers -> headers.setBearerAuth(token))
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(Map.of("body", body))
                                .retrieve()
                                .body(ItemDto.class)
                )
        );

        if (dto == null
                || dto.id() == null
                || dto.id() < 1
                || dto.htmlUrl() == null) {

            throw unexpectedResponse();
        }

        return created(
                String.valueOf(dto.id()),
                dto.htmlUrl()
        );
    }

    // ------------------------------------------------------------------
    // Retry-time duplicate reconciliation
    // ------------------------------------------------------------------

    /**
     * Searches for an issue (not a pull request) containing the approval marker.
     *
     * <p>The search is restricted to issues updated since the outbox row was
     * created, with a small clock-skew margin supplied by OutboxWorker.
     *
     * <p>Fails closed if all configured pages are full. In that case the
     * marker may exist on a later page, so creating another issue would
     * risk a duplicate.
     */
    public Optional<Created> findIssueWithMarker(
            long userId,
            String fullName,
            String marker,
            Instant since
    ) {

        requireUserId(userId);
        requireMarker(marker);
        Objects.requireNonNull(since, "since");

        for (int page = 1; page <= MARKER_SEARCH_PAGES; page++) {

            URI requestUri = UriComponentsBuilder
                    .fromUri(uri(fullName, "issues"))
                    .queryParam("state", "all")
                    .queryParam("sort", "created")
                    .queryParam("direction", "desc")
                    .queryParam(
                            "since",
                            since.truncatedTo(ChronoUnit.SECONDS).toString()
                    )
                    .queryParam("per_page", PER_PAGE)
                    .queryParam("page", page)
                    .build()
                    .encode()
                    .toUri();

            List<ItemDto> items = list(userId, fullName, requestUri);

            for (ItemDto issue : items) {

                if (issue != null
                        && issue.pullRequest() == null
                        && issue.number() != null
                        && issue.number() > 0
                        && issue.htmlUrl() != null
                        && issue.body() != null
                        && issue.body().contains(marker)) {

                    return Optional.of(
                            created(
                                    String.valueOf(issue.number()),
                                    issue.htmlUrl()
                            )
                    );
                }
            }

            if (items.size() < PER_PAGE) {
                return Optional.empty();
            }
        }

        /*
         * All pages were full. We cannot prove that the marker does not
         * exist on a later page. Do not create another issue.
         */
        throw incompleteMarkerSearch();
    }

    /**
     * Searches comments on one pull request for the approval marker.
     *
     * <p>GitHub's per-issue comments endpoint is ordered by ascending ID.
     * If the configured page limit is reached with full pages, the result
     * is treated as incomplete and no subsequent write is allowed.
     */
    public Optional<Created> findCommentWithMarker(
            long userId,
            String fullName,
            int prNumber,
            String marker,
            Instant since
    ) {

        requireUserId(userId);
        requireMarker(marker);
        Objects.requireNonNull(since, "since");

        int safePrNumber = positive(prNumber);

        for (int page = 1; page <= MARKER_SEARCH_PAGES; page++) {

            URI requestUri = UriComponentsBuilder
                    .fromUri(
                            uri(
                                    fullName,
                                    "issues",
                                    String.valueOf(safePrNumber),
                                    "comments"
                            )
                    )
                    .queryParam(
                            "since",
                            since.truncatedTo(ChronoUnit.SECONDS).toString()
                    )
                    .queryParam("per_page", PER_PAGE)
                    .queryParam("page", page)
                    .build()
                    .encode()
                    .toUri();

            List<ItemDto> comments = list(userId, fullName, requestUri);

            for (ItemDto comment : comments) {

                if (comment != null
                        && comment.id() != null
                        && comment.id() > 0
                        && comment.htmlUrl() != null
                        && comment.body() != null
                        && comment.body().contains(marker)) {

                    return Optional.of(
                            created(
                                    String.valueOf(comment.id()),
                                    comment.htmlUrl()
                            )
                    );
                }
            }

            if (comments.size() < PER_PAGE) {
                return Optional.empty();
            }
        }

        /*
         * A full final page means the marker could be outside the
         * scanned range. Fail closed instead of risking a duplicate.
         */
        throw incompleteMarkerSearch();
    }

    // ------------------------------------------------------------------
    // HTTP list helper
    // ------------------------------------------------------------------

    private List<ItemDto> list(
            long userId,
            String fullName,
            URI requestUri
    ) {

        List<ItemDto> items = call(() ->
                tokens.withRepoToken(
                        userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.ISSUES_READ,
                        token -> http.get()
                                .uri(requestUri)
                                .headers(headers -> headers.setBearerAuth(token))
                                .retrieve()
                                .body(new ParameterizedTypeReference<List<ItemDto>>() {
                                })
                )
        );

        return items == null
                ? List.of()
                : items;
    }

    // ------------------------------------------------------------------
    // URI construction
    // ------------------------------------------------------------------

    private URI uri(
            String fullName,
            String... tail
    ) {

        String safe = AgentGuards.safeRepoFullName(fullName);

        if (safe == null || safe.isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid repository name"
            );
        }

        int slash = safe.indexOf('/');

        if (slash <= 0
                || slash != safe.lastIndexOf('/')
                || slash == safe.length() - 1) {

            throw new IllegalArgumentException(
                    "Invalid repository name"
            );
        }

        String owner = safe.substring(0, slash);
        String repository = safe.substring(slash + 1);

        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString(baseUrl)
                .pathSegment("repos", owner, repository);

        for (String segment : tail) {

            if (segment == null || segment.isBlank()) {
                throw new IllegalArgumentException(
                        "Invalid GitHub API path segment"
                );
            }

            builder.pathSegment(segment);
        }

        return builder
                .build()
                .encode()
                .toUri();
    }

    // ------------------------------------------------------------------
    // Response validation
    // ------------------------------------------------------------------

    /**
     * Validates the GitHub response identifier and HTML URL before
     * the result is persisted to the outbox.
     * <p>
     * GitHub comment HTML URLs may contain a fragment such as
     * #issuecomment-123, so fragments are allowed.
     */
    private static Created created(
            String id,
            String url
    ) {

        if (id == null
                || id.isBlank()
                || id.length() > MAX_EXTERNAL_ID_LENGTH
                || !id.matches("[1-9][0-9]{0,49}")) {

            throw unexpectedResponse();
        }

        if (url == null
                || url.isBlank()
                || url.length() > MAX_EXTERNAL_URL_LENGTH
                || url.chars().anyMatch(Character::isWhitespace)) {

            throw unexpectedResponse();
        }

        URI parsed;

        try {
            parsed = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw unexpectedResponse();
        }

        if (!parsed.isAbsolute()
                || !"https".equalsIgnoreCase(parsed.getScheme())
                || parsed.getHost() == null
                || parsed.getRawUserInfo() != null
                || parsed.getRawPath() == null
                || parsed.getRawPath().length() < 2) {

            throw unexpectedResponse();
        }

        return new Created(id, url);
    }

    // ------------------------------------------------------------------
    // Input validation
    // ------------------------------------------------------------------

    private static void requireUserId(long userId) {

        if (userId <= 0) {
            throw new IllegalArgumentException(
                    "userId must be positive"
            );
        }
    }

    private static void requireText(
            String value,
            String field,
            int maxLength
    ) {

        if (value == null
                || value.isBlank()
                || value.length() > maxLength
                || value.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "Invalid " + field
            );
        }
    }

    private static void requireMarker(String marker) {

        if (marker == null
                || marker.isBlank()
                || marker.length() > 200
                || marker.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "Invalid approval marker"
            );
        }
    }

    private static int positive(int number) {

        if (number < 1) {
            throw new GitHubActionException(
                    ActionErrorCode.GITHUB_VALIDATION_FAILED,
                    false
            );
        }

        return number;
    }

    private static GitHubActionException unexpectedResponse() {

        return new GitHubActionException(
                ActionErrorCode.GITHUB_UNEXPECTED_RESPONSE,
                false
        );
    }

    private static GitHubActionException incompleteMarkerSearch() {

        /*
         * Safe retry: do not post when marker reconciliation is incomplete.
         * The outbox retry limit eventually prevents an infinite loop.
         */
        return new GitHubActionException(
                ActionErrorCode.GITHUB_UNAVAILABLE,
                true
        );
    }

    // ------------------------------------------------------------------
    // Exception mapping
    // ------------------------------------------------------------------

    /**
     * Executes a request while converting failures to stable error codes.
     * <p>
     * No response body, raw exception message, token or header is attached
     * to the resulting application exception.
     */
    private static <T> T call(Supplier<T> request) {

        try {

            return request.get();

        } catch (GitHubActionException e) {

            throw e;

        } catch (GitHubPrException e) {

            if (e.code() == AgentErrorCode.GITHUB_REAUTH_REQUIRED) {

                throw new GitHubActionException(
                        ActionErrorCode.GITHUB_REAUTH_REQUIRED,
                        false
                );
            }

            // GitHub App mode failures (from the token source) keep their meaning
            switch (e.code()) {
                case GITHUB_APP_NOT_INSTALLED -> throw new GitHubActionException(ActionErrorCode.GITHUB_APP_NOT_INSTALLED, false);
                case GITHUB_ACCESS_DENIED -> throw new GitHubActionException(ActionErrorCode.GITHUB_ACCESS_DENIED, false);
                case GITHUB_RATE_LIMITED -> throw new GitHubActionException(ActionErrorCode.GITHUB_RATE_LIMITED, true);
                case GITHUB_UNAVAILABLE -> throw new GitHubActionException(ActionErrorCode.GITHUB_UNAVAILABLE, true);
                default -> {
                }
            }

            throw new GitHubActionException(
                    ActionErrorCode.INTERNAL_ERROR,
                    false
            );

        } catch (ResourceAccessException e) {

            throw new GitHubActionException(
                    ActionErrorCode.GITHUB_UNAVAILABLE,
                    true
            );

        } catch (RestClientException e) {

            /*
             * Preserve a mapped GitHubActionException if RestClient
             * wrapped it as a cause.
             */
            Throwable cause = e;

            while (cause != null) {

                if (cause instanceof GitHubActionException actionException) {
                    throw actionException;
                }

                cause = cause.getCause();
            }

            throw new GitHubActionException(
                    ActionErrorCode.GITHUB_UNEXPECTED_RESPONSE,
                    false
            );

        } catch (RuntimeException e) {

            throw new GitHubActionException(
                    ActionErrorCode.INTERNAL_ERROR,
                    false
            );
        }
    }

    /**
     * Converts GitHub HTTP status codes to stable application error codes.
     * <p>
     * Response bodies are never read.
     */
    static GitHubActionException map(
            HttpStatusCode status,
            HttpHeaders headers
    ) {

        Objects.requireNonNull(status, "status");

        HttpHeaders safeHeaders = headers == null
                ? HttpHeaders.EMPTY
                : headers;

        int code = status.value();

        boolean rateLimited =
                "0".equals(safeHeaders.getFirst("X-RateLimit-Remaining"))
                        || safeHeaders.getFirst("Retry-After") != null;

        if (code == 429 || (code == 403 && rateLimited)) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_RATE_LIMITED,
                    true
            );
        }

        if (code == 401) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_REAUTH_REQUIRED,
                    false
            );
        }

        if (code == 403) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_ACCESS_DENIED,
                    false
            );
        }

        if (code == 404) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_NOT_FOUND,
                    false
            );
        }

        if (code == 410) {

            return new GitHubActionException(
                    ActionErrorCode.ISSUES_DISABLED,
                    false
            );
        }

        if (code == 422) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_VALIDATION_FAILED,
                    false
            );
        }

        if (code == 408 || code == 425 || status.is5xxServerError()) {

            return new GitHubActionException(
                    ActionErrorCode.GITHUB_UNAVAILABLE,
                    true
            );
        }

        return new GitHubActionException(
                ActionErrorCode.GITHUB_UNEXPECTED_RESPONSE,
                false
        );
    }
}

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

import java.time.Duration;
import java.util.List;

@Component
public class GitHubClient {

    private final RestClient http;
    private final TokenVault tokenVault;

    public GitHubClient(
            TokenVault tokenVault,
            @Value("${app.github.api-url}") String baseUrl
    ) {
        this.tokenVault = tokenVault;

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

    // List authenticated user's PUBLIC repositories
    public List<GitHubRepo> listMyRepos(Long userId, int page) {

        if (page < 1) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAGE",
                    "Page number must be at least 1."
            );
        }

        String accessToken = tokenVault.getAccessToken(
                userId,
                TokenVault.GITHUB
        );

        List<GitHubRepo> repos = http.get()

                .uri(uri -> uri
                        .path("/user/repos")
                        .queryParam("visibility", "public")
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

    // Get a specific repository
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

        String accessToken = tokenVault.getAccessToken(
                userId,
                TokenVault.GITHUB
        );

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

    // Map GitHub API errors to application errors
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
                "0".equals(headers.getFirst("X-RateLimit-Remaining"));

        boolean retryAfterPresent =
                headers.getFirst("Retry-After") != null;

        if (code == 429
                || (code == 403
                && (primaryRateLimit || retryAfterPresent))) {

            return new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "GITHUB_RATE_LIMITED",
                    "GitHub API rate limit reached. Please try again later."
            );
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

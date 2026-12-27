package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import org.springframework.http.HttpStatus;

/**
 * Phase J: a GitHub 502 / 503 / 504, which {@link GitHubRetrier} retries with backoff. Same code and message as
 * before ({@code GITHUB_ERROR}, "GitHub API returned an error: 503").
 */
public class GitHubTransientException extends ApiException {

    private final int statusCode;

    public GitHubTransientException(int statusCode) {
        super(HttpStatus.BAD_GATEWAY, "GITHUB_ERROR", "GitHub API returned an error: " + statusCode);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}

package io.github.syedayan990.codesentinel.github;

import io.github.syedayan990.codesentinel.common.ApiException;

import org.springframework.http.HttpStatus;

/**
 * A GitHub 502 / 503 / 504, which {@link GitHubRetrier} retries with backoff. Same code and message as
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

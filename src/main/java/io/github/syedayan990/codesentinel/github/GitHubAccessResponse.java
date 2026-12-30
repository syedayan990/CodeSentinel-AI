package io.github.syedayan990.codesentinel.github;

/**
 * GET /api/github/access: what the stored GitHub authorization lets CodeSentinel read.
 * privateRepositories is true only when the token carries GitHub's "repo" scope.
 */
public record GitHubAccessResponse(boolean privateRepositories) {
}

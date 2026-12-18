package in.CodeSentinel.CodeSentinel_AI.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GitHubCommit(String sha) {
}
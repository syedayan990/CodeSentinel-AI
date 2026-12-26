package in.CodeSentinel.CodeSentinel_AI.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Part 11: {@code GET /repos/{owner}/{repo}/compare/{base}...{head}}. {@code status} is "ahead", "behind",
 * "diverged" or "identical"; {@code files} lists at most {@link #MAX_FILES} files.
 * <p>
 * The counts are nullable so that a response missing one of them still deserializes and is rejected by
 * {@link GitHubClient#compareCommits} as GITHUB_ERROR (a primitive would make Jackson 3 throw a raw
 * RestClientException, bypassing the incremental indexer's fallback to a full index).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GitHubCompare(
        String status,
        @JsonProperty("ahead_by") Integer aheadBy,
        @JsonProperty("behind_by") Integer behindBy,
        @JsonProperty("total_commits") Integer totalCommits,
        List<GitHubCompareFile> files
) {

    /**
     * GitHub returns at most this many files; a list this long may be cut short.
     */
    public static final int MAX_FILES = 300;

    public GitHubCompare {
        files = files == null ? List.of() : List.copyOf(files);
    }
}
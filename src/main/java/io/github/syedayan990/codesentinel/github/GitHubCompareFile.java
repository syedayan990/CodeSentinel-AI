package io.github.syedayan990.codesentinel.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * One changed file entry from a GitHub compare response.
 * <p>
 * {@code status} can be: added, removed, modified, renamed, copied,
 * changed or unchanged.
 * <p>
 * {@code filename} is the file path reported by GitHub.
 * {@code previousFilename} is populated for renamed files.
 * <p>
 * {@code sha} is the Git blob SHA associated with the changed-file entry.
 * Consumers must interpret it together with {@code status}; a removed
 * file must not be treated as having new content to index.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GitHubCompareFile(
        String filename,
        String status,
        @JsonProperty("previous_filename") String previousFilename,
        String sha
) {
}
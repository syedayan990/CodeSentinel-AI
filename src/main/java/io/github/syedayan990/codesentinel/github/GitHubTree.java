package io.github.syedayan990.codesentinel.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GitHubTree
        (String sha,
         List<GitHubTreeEntry> tree,
         boolean truncated) {
}
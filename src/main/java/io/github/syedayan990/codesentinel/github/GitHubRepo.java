
package io.github.syedayan990.codesentinel.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GitHubRepo(

        long id,

        @JsonProperty("full_name")
        String fullName,

        @JsonProperty("default_branch")
        String defaultBranch,

        @JsonProperty("private")
        boolean isPrivate,

        String description,

        @JsonProperty("html_url")
        String htmlUrl

) {
}

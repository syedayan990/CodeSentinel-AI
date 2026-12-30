package io.github.syedayan990.codesentinel.github;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * GET /user/repos through GitHubClient against MockRestServiceServer (no real GitHub). Private repositories are
 * requested only when the vaulted token has the "repo" scope; each call uses the caller's own token.
 */
class GitHubClientListReposTest {

    private static final String API = "https://api.github.test";
    private static final String TOKEN = "gho_unit_test_token_not_real";

    private TokenVault vault;
    private GitHubClient client;
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        vault = mock(TokenVault.class);
        when(vault.getAccessToken(7L, TokenVault.GITHUB)).thenReturn(TOKEN);
        client = new GitHubClient(vault, API);
        RestClient production = (RestClient) ReflectionTestUtils.getField(client, "http");
        RestClient.Builder builder = production.mutate();
        server = MockRestServiceServer.bindTo(builder).build();
        ReflectionTestUtils.setField(client, "http", builder.build());
    }

    private static final String BODY = """
            [{"id": 1, "full_name": "octo/public-api", "default_branch": "main", "private": false,
              "description": "Public", "html_url": "https://github.com/octo/public-api", "owner": {"login": "octo"}},
             {"id": 2, "full_name": "octo/secret-api", "default_branch": "dev", "private": true,
              "description": null, "html_url": "https://github.com/octo/secret-api"}]
            """;

    @Test
    void withoutTheRepoScopeOnlyPublicRepositoriesAreRequested() {
        when(vault.getScopes(7L, TokenVault.GITHUB)).thenReturn(Set.of("read:user"));
        server.expect(once(), requestTo(API + "/user/repos?visibility=public&per_page=50&page=2&sort=updated"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        assertThat(client.listMyRepos(7L, 2)).isEmpty();
        assertThat(client.canReadPrivateRepos(7L)).isFalse();
        server.verify();
    }

    @Test
    void withTheRepoScopePrivateRepositoriesAreIncludedAndMapped() {
        when(vault.getScopes(7L, TokenVault.GITHUB)).thenReturn(Set.of("repo", "read:user"));
        server.expect(once(), requestTo(API + "/user/repos?visibility=all&per_page=50&page=1&sort=updated"))
                .andRespond(withSuccess(BODY, MediaType.APPLICATION_JSON));

        List<GitHubRepo> repos = client.listMyRepos(7L, 1);

        assertThat(repos).extracting(GitHubRepo::fullName).containsExactly("octo/public-api", "octo/secret-api");
        assertThat(repos.get(1).isPrivate()).isTrue();
        assertThat(repos.get(1).defaultBranch()).isEqualTo("dev");
        assertThat(client.canReadPrivateRepos(7L)).isTrue();
        server.verify();
    }

    @Test
    void publicRepoScopeAloneDoesNotUnlockPrivateRepositories() {
        when(vault.getScopes(7L, TokenVault.GITHUB)).thenReturn(Set.of("public_repo"));
        assertThat(client.canReadPrivateRepos(7L)).isFalse();
    }

    @Test
    void rateLimitAndRevokedTokensAreMappedToClearErrors() {
        when(vault.getScopes(7L, TokenVault.GITHUB)).thenReturn(Set.of());
        server.expect(once(), requestTo(API + "/user/repos?visibility=public&per_page=50&page=1&sort=updated"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).header("X-RateLimit-Remaining", "0"));
        assertThatThrownBy(() -> client.listMyRepos(7L, 1))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_RATE_LIMITED"));

        server.reset();
        server.expect(once(), requestTo(API + "/user/repos?visibility=public&per_page=50&page=1&sort=updated"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> client.listMyRepos(7L, 1))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("GITHUB_REAUTH_REQUIRED"));
    }

    @Test
    void pageMustBePositive() {
        assertThatThrownBy(() -> client.listMyRepos(7L, 0))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_PAGE"));
    }
}

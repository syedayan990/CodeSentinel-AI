package io.github.syedayan990.codesentinel.rag;

import com.openai.errors.PermissionDeniedException;
import com.openai.errors.UnauthorizedException;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A rejected OpenAI key (401/403 from the SDK, at any depth of the cause chain) is reported as AI_NOT_CONFIGURED;
 * transient failures stay LLM_UNAVAILABLE. Neither message echoes provider text. Also covers TokenVault scope parsing.
 */
class ProviderFailureMappingTest {

    @Test
    void rejectedKeysAreAConfigurationError() {
        for (Throwable cause : new Throwable[]{mock(UnauthorizedException.class), mock(PermissionDeniedException.class)}) {
            ApiException e = RagService.providerFailure(new RuntimeException("outer sk-should-not-leak", new IllegalStateException(cause)));
            assertThat(e.getCode()).isEqualTo("AI_NOT_CONFIGURED");
            assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(e.getMessage()).contains("OPENAI_API_KEY").doesNotContain("sk-");
        }
    }

    @Test
    void transientFailuresStayRetryable() {
        for (Throwable e : new Throwable[]{new RuntimeException("timeout"), new IllegalStateException(new IOException("reset")), null}) {
            ApiException mapped = RagService.providerFailure(e);
            assertThat(mapped.getCode()).isEqualTo("LLM_UNAVAILABLE");
            assertThat(mapped.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
        }
    }

    @Test
    void githubScopesAreParsedFromCommaOrSpaceSeparatedLists() throws Exception {
        Method parse = TokenVault.class.getDeclaredMethod("parseScopes", String.class);
        parse.setAccessible(true);
        assertThat(parse.invoke(null, "repo,read:user")).isEqualTo(Set.of("repo", "read:user"));
        assertThat(parse.invoke(null, " repo  read:user ")).isEqualTo(Set.of("repo", "read:user"));
        assertThat(parse.invoke(null, "public_repo")).isEqualTo(Set.of("public_repo"));
        assertThat(parse.invoke(null, "")).isEqualTo(Set.of());
        assertThat(parse.invoke(null, (Object) null)).isEqualTo(Set.of());
    }
}

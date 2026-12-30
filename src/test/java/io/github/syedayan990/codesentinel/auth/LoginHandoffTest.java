package io.github.syedayan990.codesentinel.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** LoginHandoffStore (Redis mocked) and LoginRedirects. */
class LoginHandoffTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private LoginHandoffStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        store = new LoginHandoffStore(redis, Duration.ofSeconds(60));
    }

    @Test
    void issueStoresOnlyAHashOfARandomCodeWithTheTtl() {
        String code = store.issue(42L);
        String other = store.issue(42L);

        assertThat(code).matches("^[A-Za-z0-9_-]{43}$").isNotEqualTo(other);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(values, org.mockito.Mockito.times(2)).set(key.capture(), eq("42"), eq(Duration.ofSeconds(60)));
        assertThat(key.getAllValues().get(0))
                .isEqualTo(LoginHandoffStore.key(code))
                .startsWith(LoginHandoffStore.KEY_PREFIX)
                .doesNotContain(code)
                .hasSize(LoginHandoffStore.KEY_PREFIX.length() + 64);
    }

    @Test
    @SuppressWarnings("unchecked")
    void consumeIsOneAtomicGetAndDeleteOfTheHashedKey() {
        String code = "C".repeat(43);
        when(redis.execute(any(RedisScript.class), eq(List.of(LoginHandoffStore.key(code))))).thenReturn("42", (String) null);

        assertThat(store.consume(code)).contains(42L);
        assertThat(store.consume(code)).isEmpty(); // second use: already deleted
    }

    @Test
    @SuppressWarnings("unchecked")
    void malformedCodesNeverReachRedis() {
        for (String bad : new String[]{null, "", "short", "C".repeat(44), "C".repeat(42) + "=", "C".repeat(42) + "/"}) {
            assertThat(store.consume(bad)).isEmpty();
        }
        verify(redis, never()).execute(any(RedisScript.class), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCorruptStoredValueIsRejected() {
        String code = "D".repeat(43);
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn("not-a-number");
        assertThat(store.consume(code)).isEmpty();
    }

    @Test
    void ttlIsBounded() {
        assertThatThrownBy(() -> new LoginHandoffStore(redis, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginHandoffStore(redis, Duration.ofMinutes(6))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.issue(0L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void redirectsComeOnlyFromConfigurationWithAllowlistedErrors() {
        LoginRedirects redirects = new LoginRedirects("http://localhost:5173/", false);
        assertThat(redirects.callbackUrl()).isEqualTo("http://localhost:5173/#/auth/callback");
        assertThat(redirects.errorUrl("github_access_denied")).isEqualTo("http://localhost:5173/#/login?error=github_access_denied");
        assertThat(redirects.errorUrl("<script>")).isEqualTo("http://localhost:5173/#/login?error=github_login_failed");
        assertThat(new LoginRedirects("https://app.example", true).handoffCookie("x", Duration.ofSeconds(60)).toString())
                .contains("Secure", "HttpOnly", "SameSite=Strict");

        for (String bad : new String[]{"", "javascript:alert(1)", "localhost:5173", "http://a@evil.example",
                "http://localhost:5173/?next=x", "http://localhost:5173/#x", "ftp://host"}) {
            assertThatThrownBy(() -> new LoginRedirects(bad, false)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }
}

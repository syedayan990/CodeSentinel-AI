package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.api.PingController;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase L2: the optional CORS allow-list. Empty (default) = no CORS at all, as before; when set, only the listed
 * origins get CORS headers, with credentials, and never a wildcard. Runs behind the real SecurityConfig.
 */
class CorsAllowListTest {

    @Test
    void parsingAcceptsExactOriginsAndRejectsWildcardsAndPaths() {
        assertThat(CorsAllowList.parse(null)).isEmpty();
        assertThat(CorsAllowList.parse("  ")).isEmpty();
        assertThat(CorsAllowList.parse("https://app.example.com, http://localhost:5173/,https://app.example.com"))
                .containsExactly("https://app.example.com", "http://localhost:5173");
        for (String bad : new String[]{"*", "https://*.example.com", "https://app.example.com/path", "ftp://x.example.com",
                "app.example.com", "javascript:alert(1)"}) {
            assertThatThrownBy(() -> CorsAllowList.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new CorsAllowList("").enabled()).isFalse();
        assertThat(CorsAllowList.HEADERS).contains("X-CodeSentinel-Refresh", "X-CodeSentinel-Login", "Authorization");
    }

    @TestConfiguration
    @EnableConfigurationProperties(JwtProperties.class)
    static class Props {
    }

    @Nested
    @WebMvcTest(PingController.class)
    @Import({SecurityConfig.class, JwtConfig.class, CorsAllowList.class, Props.class})
    @TestPropertySource(properties = {
            "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
            "app.jwt.issuer=codesentinel-test",
            "app.frontend.base-url=https://codesentinel.example.com",
            "app.cors.allowed-origins=https://app.example.com"
    })
    class WithAnAllowList {

        @Autowired private MockMvc mvc;
        @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
        @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

        @Test
        void aListedOriginGetsExactlyItselfWithCredentialsNeverAWildcard() throws Exception {
            MvcResult r = mvc.perform(options("/api/ping").header(HttpHeaders.ORIGIN, "https://app.example.com")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization"))
                    .andExpect(status().isOk()).andReturn();
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo("https://app.example.com");
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");

            MvcResult simple = mvc.perform(get("/api/ping").header(HttpHeaders.ORIGIN, "https://app.example.com"))
                    .andExpect(status().isOk()).andReturn();
            assertThat(simple.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo("https://app.example.com");
            assertThat(simple.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNotEqualTo("*");
        }

        @Test
        void anUnknownOriginGetsNoCorsHeaders() throws Exception {
            MvcResult r = mvc.perform(options("/api/ping").header(HttpHeaders.ORIGIN, "https://evil.example")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                    .andExpect(status().isForbidden()).andReturn();
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
        }

        @Test
        void securityRulesAreUnchanged() throws Exception {
            mvc.perform(get("/api/ping")).andExpect(status().isOk());
            mvc.perform(get("/api/repos")).andExpect(status().isUnauthorized());
        }
    }

    @Nested
    @WebMvcTest(PingController.class)
    @Import({SecurityConfig.class, JwtConfig.class, CorsAllowList.class, Props.class})
    @TestPropertySource(properties = {
            "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
            "app.jwt.issuer=codesentinel-test",
            "app.frontend.base-url=https://codesentinel.example.com"
    })
    class WithoutAnAllowList {

        @Autowired private MockMvc mvc;
        @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
        @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

        @Test
        void noOriginGetsCorsHeadersSameOriginOnly() throws Exception {
            MvcResult r = mvc.perform(get("/api/ping").header(HttpHeaders.ORIGIN, "https://app.example.com"))
                    .andReturn();
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
            assertThat(r.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
        }
    }
}

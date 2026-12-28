package in.CodeSentinel.CodeSentinel_AI.deploy;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.ForwardedHeaderFilter;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Phase L2: {@code server.forward-headers-strategy: framework} installs Spring's {@link ForwardedHeaderFilter}. With
 * the headers the proxy sets, the backend sees the EXTERNAL https URL, which is what Spring Security uses for the OAuth
 * redirect URI ({baseUrl}/login/oauth2/code/github) and what makes the request "secure" for cookies. Without the
 * filter it would see the internal http://backend:8080.
 */
class ForwardedHeadersTest {

    @RestController
    static class Echo {
        @GetMapping("/echo")
        String echo(HttpServletRequest request) {
            return ServletUriComponentsBuilder.fromCurrentContextPath().toUriString() + " secure=" + request.isSecure();
        }
    }

    private static String call(MockMvc mvc) throws Exception {
        return mvc.perform(get("/echo").header("Host", "backend:8080")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "codesentinel.example.com")
                        .header("X-Forwarded-Port", "443"))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void behindTheProxyTheBackendSeesTheExternalHttpsOrigin() throws Exception {
        MockMvc withFilter = MockMvcBuilders.standaloneSetup(new Echo()).addFilters(new ForwardedHeaderFilter()).build();
        assertThat(call(withFilter)).isEqualTo("https://codesentinel.example.com secure=true");

        MockMvc without = MockMvcBuilders.standaloneSetup(new Echo()).build();
        assertThat(call(without)).startsWith("http://").contains("secure=false");
    }
}

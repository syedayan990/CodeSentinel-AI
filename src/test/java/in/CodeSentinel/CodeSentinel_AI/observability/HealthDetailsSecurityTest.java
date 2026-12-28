package in.CodeSentinel.CodeSentinel_AI.observability;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase K4: the real Spring Boot health endpoint behind {@link HealthSecurityConfiguration}, with the show-details
 * settings of application.yml. A fake health indicator stands in for database / Redis (no connection is made).
 */
@SpringBootTest(classes = HealthDetailsSecurityTest.App.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "server.port=8080",
                "management.server.port=8080",                  // same port: the endpoints are in this context
                "management.endpoints.web.exposure.include=health,info",
                "management.endpoint.health.show-details=when-authorized",
                "management.endpoint.health.show-components=when-authorized",
                "management.endpoint.health.roles=PROMETHEUS_SCRAPE",
                "management.endpoint.health.probes.enabled=true",
                "app.observability.prometheus-scrape-password=unit-test-scrape-password-not-real"
        })
@AutoConfigureMockMvc
class HealthDetailsSecurityTest {

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration.class,
            org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
            org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration.class,
            org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration.class,
            org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration.class,
            org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration.class,
            org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration.class,
            org.springframework.boot.servlet.autoconfigure.actuate.web.ServletManagementContextAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.actuate.endpoint.AvailabilityProbesAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.application.AvailabilityHealthContributorAutoConfiguration.class,
            org.springframework.boot.webmvc.autoconfigure.actuate.endpoint.web.WebMvcHealthEndpointExtensionAutoConfiguration.class,
            org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration.class
    })
    @EnableConfigurationProperties(ObservabilityProperties.class)
    @Import(HealthSecurityConfiguration.class)
    static class App {

        /** Stands in for the database / Redis indicators: its details must never reach an anonymous caller. */
        @Bean
        HealthIndicator fakeStore() {
            return () -> Health.up().withDetail("version", "internal-detail-17.2").build();
        }
    }

    @Autowired private MockMvc mvc;

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void anonymousHealthIsOnlyUpOrDown() throws Exception {
        MvcResult r = mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).contains("\"status\":\"UP\"").doesNotContain("internal-detail").doesNotContain("components")
                .doesNotContain("fakeStore");
    }

    @Test
    void theScrapeUserSeesDetailsAndComponents() throws Exception {
        MvcResult r = mvc.perform(get("/actuator/health").header(HttpHeaders.AUTHORIZATION,
                        basic("prometheus", "unit-test-scrape-password-not-real")))
                .andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getContentAsString()).contains("components").contains("internal-detail-17.2");
    }

    @Test
    void wrongCredentialsAre401AndProbesArePublic() throws Exception {
        mvc.perform(get("/actuator/health").header(HttpHeaders.AUTHORIZATION, basic("prometheus", "wrong-password")))
                .andExpect(status().isUnauthorized());
        assertThat(mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString()).contains("\"status\":\"UP\"").doesNotContain("internal-detail");
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }
}

package in.CodeSentinel.CodeSentinel_AI.observability;

import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Part 12: HTTP Basic protection for the Prometheus scrape endpoint ({@code /actuator/prometheus} on the
 * management port, {@code management.server.port}, 8081 by default; never tunnelled).
 *
 * <p>This chain matches ONLY the Prometheus endpoint and runs before the existing {@code /api/**} chain (order 1)
 * and the web/OAuth2-login chain (order 2), which are not changed. Health and info stay as configured there.
 *
 * <ul>
 *   <li>Password set ({@code PROMETHEUS_SCRAPE_PASSWORD}): user {@value #SCRAPE_USER} with that password, stored
 *       only as a {@code {bcrypt}} hash in an in-memory user store scoped to THIS chain (not a global
 *       UserDetailsService bean). Missing or wrong credentials give 401.</li>
 *   <li>Password blank: every request is denied (403) and no user exists.</li>
 * </ul>
 * Stateless, no CSRF (scrapes are GETs without cookies), no session.
 */
@Configuration(proxyBeanMethods = false)
public class PrometheusSecurityConfiguration {

    static final String SCRAPE_USER = "prometheus";
    static final String SCRAPE_ROLE = "PROMETHEUS_SCRAPE";

    @Bean
    @Order(0)
    SecurityFilterChain prometheusScrapeSecurity(HttpSecurity http, ObservabilityProperties props) throws Exception {

        http
                .securityMatcher(EndpointRequest.to(PrometheusScrapeEndpoint.class))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable());

        if (!props.scrapeEnabled()) {
            http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll());
            return http.build();
        }

        PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();   // {bcrypt} by default
        UserDetails scraper = User.withUsername(SCRAPE_USER)
                .password(encoder.encode(props.prometheusScrapePassword()))
                .roles(SCRAPE_ROLE)
                .build();
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(new InMemoryUserDetailsManager(scraper));
        provider.setPasswordEncoder(encoder);

        http
                .authenticationManager(new ProviderManager(provider))
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole(SCRAPE_ROLE))
                .httpBasic(Customizer.withDefaults());

        return http.build();
    }
}

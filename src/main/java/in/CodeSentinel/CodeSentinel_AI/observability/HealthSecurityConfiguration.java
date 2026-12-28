package in.CodeSentinel.CodeSentinel_AI.observability;

import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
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
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Phase K4: {@code /actuator/health} (and its liveness / readiness groups) on the management port.
 *
 * <p>Health stays public, but with {@code management.endpoint.health.show-details: when-authorized} an anonymous caller
 * only sees {@code {"status":"UP"}} (or DOWN). The Prometheus scrape user (the same {@code PROMETHEUS_SCRAPE} role and
 * password as {@link PrometheusSecurityConfiguration}, which is unchanged) may send HTTP Basic credentials here and
 * then sees the details and components. Wrong credentials are 401. No password set: nobody can authenticate, so
 * details are never shown. Stateless, no CSRF (GET only), no session.
 */
@Configuration(proxyBeanMethods = false)
public class HealthSecurityConfiguration {

    @Bean
    @Order(0)
    SecurityFilterChain healthSecurity(HttpSecurity http, ObservabilityProperties props) throws Exception {

        http
                .securityMatcher(EndpointRequest.to(HealthEndpoint.class))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());

        if (props.scrapeEnabled()) {
            PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
            DaoAuthenticationProvider provider = new DaoAuthenticationProvider(new InMemoryUserDetailsManager(
                    User.withUsername(PrometheusSecurityConfiguration.SCRAPE_USER)
                            .password(encoder.encode(props.prometheusScrapePassword()))
                            .roles(PrometheusSecurityConfiguration.SCRAPE_ROLE)
                            .build()));
            provider.setPasswordEncoder(encoder);
            http.authenticationManager(new ProviderManager(provider)).httpBasic(Customizer.withDefaults());
        }

        return http.build();
    }
}

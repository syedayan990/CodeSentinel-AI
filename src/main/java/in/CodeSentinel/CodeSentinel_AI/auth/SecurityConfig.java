package in.CodeSentinel.CodeSentinel_AI.auth;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain apiSecurity(
            HttpSecurity http,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            ObjectProvider<CorsAllowList> corsAllowList)
            throws Exception {

        // Phase L2: CORS only for an explicit allow-list (APP_CORS_ALLOWED_ORIGINS); empty (default) = same-origin,
        // nothing configured, exactly as before. The authorization rules below are unchanged.
        CorsAllowList cors = corsAllowList.getIfAvailable();
        if (cors != null && cors.enabled()) {
            http.cors(c -> c.configurationSource(cors.source()));
        }

        http
                // Part 12: the MCP endpoint (/mcp) uses this same stateless JWT chain. Bearer tokens are read only
                // from the Authorization header (Spring Security's default resolver ignores query parameters).
                .securityMatcher("/api/**", "/mcp", "/mcp/**")
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/ping").permitAll()
                        // Part 11: GitHub cannot send a JWT; the controller verifies the HMAC signature instead.
                        .requestMatchers(HttpMethod.POST, "/api/webhooks/github").permitAll()
                        // GitHub sign-in hand-off: the HttpOnly cookie is the credential (AuthExchangeController).
                        .requestMatchers(HttpMethod.POST, "/api/auth/exchange").permitAll()
                        // Phase K: the HttpOnly refresh cookie is the credential; RefreshCookies checks the CSRF
                        // header and the Origin. logout-all needs the access JWT like every other endpoint.
                        .requestMatchers(HttpMethod.POST, "/api/auth/refresh", "/api/auth/logout").permitAll()
                        .anyRequest().authenticated())
                .sessionManagement(s -> s.sessionCreationPolicy(
                        SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .oauth2ResourceServer(rs -> rs.jwt(
                        jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)));

        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain webSecurity(
            HttpSecurity http,
            ClientRegistrationRepository clientRegistrations,
            OAuth2LoginSuccessHandler successHandler,
            @Value("${app.frontend.base-url}") String frontendBaseUrl,
            @Value("${app.auth.cookie-secure:true}") boolean secureCookie)
            throws Exception {

        // Cancel on GitHub, a failed state check or an unreachable GitHub: back to the frontend sign-in page.
        OAuth2LoginFailureHandler failureHandler =
                new OAuth2LoginFailureHandler(new LoginRedirects(frontendBaseUrl, secureCookie));

        // PKCE as before; "?scope_upgrade=public_repo|repo" additionally asks GitHub for write permission (Part 8)
        GitHubScopeUpgradeResolver resolver =
                new GitHubScopeUpgradeResolver(
                        clientRegistrations,
                        "/oauth2/authorization"
                );

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/info",
                                "/error",
                                "/login/**",
                                "/oauth2/**"
                        ).permitAll()
                        .anyRequest().authenticated())
                .oauth2Login(oauth -> oauth
                        .authorizationEndpoint(a -> a.authorizationRequestResolver(resolver))
                        .successHandler(successHandler)
                        .failureHandler(failureHandler));

        return http.build();
    }
}

package in.CodeSentinel.CodeSentinel_AI.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain apiSecurity
            (HttpSecurity http,
             JwtAuthenticationConverter jwtAuthenticationConverter)
            throws Exception {
        http
                .securityMatcher("/api/**")
                .authorizeHttpRequests
                        (auth -> auth
                                .requestMatchers("/api/ping").permitAll()
                                .anyRequest().authenticated())
                .sessionManagement
                        (s -> s.sessionCreationPolicy
                                (SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .oauth2ResourceServer(rs -> rs.jwt
                        (jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)));
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain webSecurity
            (HttpSecurity http,
             ClientRegistrationRepository clientRegistrations,
             OAuth2LoginSuccessHandler successHandler)
            throws Exception {
        DefaultOAuth2AuthorizationRequestResolver resolver =
                new DefaultOAuth2AuthorizationRequestResolver
                        (clientRegistrations, "/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer
                (OAuth2AuthorizationRequestCustomizers.withPkce());

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/info", "/error",
                                "/login/**", "/oauth2/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2Login(oauth -> oauth
                        .authorizationEndpoint
                                (a -> a.authorizationRequestResolver(resolver))
                        .successHandler(successHandler));
        return http.build();
    }
}
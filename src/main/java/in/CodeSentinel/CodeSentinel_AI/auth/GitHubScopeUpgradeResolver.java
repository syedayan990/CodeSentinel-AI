//package in.CodeSentinel.CodeSentinel_AI.auth;
//
//import jakarta.servlet.http.HttpServletRequest;
//import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
//import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
//import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
//import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
//import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
//import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
//import org.springframework.web.util.UriComponentsBuilder;
//import org.springframework.web.util.UriUtils;
//
//import java.nio.charset.StandardCharsets;
//import java.util.LinkedHashSet;
//import java.util.Set;
//
/// **
// * GitHub authorization requests with PKCE (as before) plus an opt-in write-scope upgrade (Part 8).
// *
// * <p>{@code /oauth2/authorization/github?scope_upgrade=public_repo} (or {@code repo}) asks GitHub for that
// * scope in addition to the registration's configured scopes. Only those two values are honoured, only for the
// * {@code github} registration and only when given once; anything else is ignored and the normal read-only
// * login proceeds, so a crafted link can never request other scopes.
// */
//public final class GitHubScopeUpgradeResolver implements OAuth2AuthorizationRequestResolver {
//
//    public static final String PARAM = "scope_upgrade";
//    static final String REGISTRATION = "github";
//    static final Set<String> ALLOWED_UPGRADES = Set.of("public_repo", "repo");
//
//    private final DefaultOAuth2AuthorizationRequestResolver delegate;
//
//    public GitHubScopeUpgradeResolver(ClientRegistrationRepository clientRegistrations, String authorizationRequestBaseUri) {
//        this.delegate = new DefaultOAuth2AuthorizationRequestResolver(clientRegistrations, authorizationRequestBaseUri);
//        this.delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
//    }
//
//    @Override
//    public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
//        return upgrade(request, delegate.resolve(request));
//    }
//
//    @Override
//    public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
//        return upgrade(request, delegate.resolve(request, clientRegistrationId));
//    }
//
//    private static OAuth2AuthorizationRequest upgrade(HttpServletRequest request, OAuth2AuthorizationRequest authorization) {
//        if (authorization == null) {
//            return null;
//        }
//        String scope = requestedUpgrade(request);
//        if (scope == null || !REGISTRATION.equals(authorization.getAttribute(OAuth2ParameterNames.REGISTRATION_ID))) {
//            return authorization;
//        }
//        Set<String> scopes = new LinkedHashSet<>(authorization.getScopes());
//        if (!scopes.add(scope)) {
//            return authorization;   // already requested
//        }
//        // The delegate has already built the redirect URI; rebuild its scope parameter to match.
//        String uri = UriComponentsBuilder.fromUriString(authorization.getAuthorizationRequestUri())
//                .replaceQueryParam(OAuth2ParameterNames.SCOPE,
//                        UriUtils.encodeQueryParam(String.join(" ", scopes), StandardCharsets.UTF_8))
//                .build(true)
//                .toUriString();
//        return OAuth2AuthorizationRequest.from(authorization)
//                .scopes(scopes)
//                .authorizationRequestUri(uri)
//                .build();
//    }
//
//    /** The single allowed upgrade scope in the request, or null. */
//    static String requestedUpgrade(HttpServletRequest request) {
//        String[] values = request.getParameterValues(PARAM);
//        if (values == null || values.length != 1) {
//            return null;
//        }
//        return ALLOWED_UPGRADES.contains(values[0]) ? values[0] : null;
//    }
//}


package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * OAuth2 authorization resolver with an optional GitHub write-scope upgrade.
 *
 * <p>Normal login:
 *
 * /oauth2/authorization/github
 *
 * Uses the scopes configured in the GitHub ClientRegistration.
 *
 * <p>Public repository write permission:
 *
 * /oauth2/authorization/github?scope_upgrade=public_repo
 *
 * <p>Private repository write permission:
 *
 * /oauth2/authorization/github?scope_upgrade=repo
 *
 * <p>Only the two explicitly allowlisted scopes can be added.
 * The original registration scopes are preserved.
 *
 * <p>Both normal and upgraded authorization requests use PKCE.
 * Other OAuth registrations are not affected.
 */
public final class GitHubScopeUpgradeResolver
        implements OAuth2AuthorizationRequestResolver {

    public static final String PARAMETER = "scope_upgrade";

    static final Set<String> ALLOWED_SCOPES = Set.of(
            "public_repo",
            "repo"
    );

    private final DefaultOAuth2AuthorizationRequestResolver standard;

    private final Map<String, DefaultOAuth2AuthorizationRequestResolver> upgrades;

    private final String baseUri;

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    public GitHubScopeUpgradeResolver(
            ClientRegistrationRepository registrations,
            String baseUri
    ) {

        Objects.requireNonNull(
                registrations,
                "registrations"
        );

        this.baseUri = normalizeBaseUri(baseUri);

        // Normal OAuth2 authorization flow with PKCE.
        this.standard = withPkce(
                new DefaultOAuth2AuthorizationRequestResolver(
                        registrations,
                        this.baseUri
                )
        );

        // --------------------------------------------------------------
        // Read original GitHub registration scopes
        // --------------------------------------------------------------

        ClientRegistration github =
                registrations.findByRegistrationId(TokenVault.GITHUB);

        Set<String> baseScopes = github == null
                ? Set.of()
                : Set.copyOf(github.getScopes());

        /*
         * Each upgraded resolver uses the same GitHub ClientRegistration.
         * Only the extra, allowlisted scope changes.
         */
        this.upgrades = Map.of(
                "public_repo",
                upgrade(
                        registrations,
                        this.baseUri,
                        baseScopes,
                        "public_repo"
                ),

                "repo",
                upgrade(
                        registrations,
                        this.baseUri,
                        baseScopes,
                        "repo"
                )
        );
    }

    // ------------------------------------------------------------------
    // Resolve using the request path
    // ------------------------------------------------------------------

    /**
     * Resolves an authorization request from the standard authorization
     * endpoint path.
     *
     * <p>The scope upgrade is selected only when the request path targets
     * the GitHub authorization endpoint.
     */
    @Override
    public OAuth2AuthorizationRequest resolve(
            HttpServletRequest request
    ) {

        Objects.requireNonNull(request, "request");

        boolean githubRequest = isGitHubAuthorizationPath(request);

        DefaultOAuth2AuthorizationRequestResolver selected =
                pick(request, githubRequest);

        return selected.resolve(request);
    }

    // ------------------------------------------------------------------
    // Resolve using an explicit registration ID
    // ------------------------------------------------------------------

    /**
     * Resolves an authorization request for an explicitly supplied
     * client registration.
     *
     * <p>The scope upgrade is applied only when the registration ID
     * is exactly the configured GitHub registration ID.
     */
    @Override
    public OAuth2AuthorizationRequest resolve(
            HttpServletRequest request,
            String clientRegistrationId
    ) {

        Objects.requireNonNull(request, "request");

        boolean githubRegistration =
                TokenVault.GITHUB.equals(clientRegistrationId);

        DefaultOAuth2AuthorizationRequestResolver selected =
                pick(request, githubRegistration);

        return selected.resolve(
                request,
                clientRegistrationId
        );
    }

    // ------------------------------------------------------------------
    // Select resolver
    // ------------------------------------------------------------------

    private DefaultOAuth2AuthorizationRequestResolver pick(
            HttpServletRequest request,
            boolean githubTarget
    ) {

        if (!githubTarget) {
            return standard;
        }

        String wanted = requestedScope(request);

        if (wanted == null || !ALLOWED_SCOPES.contains(wanted)) {
            return standard;
        }

        return upgrades.get(wanted);
    }

    // ------------------------------------------------------------------
    // Read scope-upgrade parameter
    // ------------------------------------------------------------------

    /**
     * Accepts exactly one scope_upgrade parameter.
     *
     * <p>Missing, repeated, blank or unrecognized parameters do not
     * activate an upgrade.
     */
    private static String requestedScope(
            HttpServletRequest request
    ) {

        String[] values = request.getParameterValues(PARAMETER);

        if (values == null || values.length != 1) {
            return null;
        }

        String value = values[0];

        if (value == null || value.isBlank()) {
            return null;
        }

        return value;
    }

    // ------------------------------------------------------------------
    // GitHub authorization path check
    // ------------------------------------------------------------------

    /**
     * Checks the request URI against this resolver's configured
     * authorization base URI.
     *
     * <p>Using endsWith also supports applications deployed behind
     * a servlet context path.
     */
    private boolean isGitHubAuthorizationPath(
            HttpServletRequest request
    ) {

        String requestUri = request.getRequestURI();

        if (requestUri == null) {
            return false;
        }

        String expectedSuffix =
                baseUri + "/" + TokenVault.GITHUB;

        return requestUri.endsWith(expectedSuffix);
    }

    // ------------------------------------------------------------------
    // Build upgraded resolver
    // ------------------------------------------------------------------

    private static DefaultOAuth2AuthorizationRequestResolver upgrade(
            ClientRegistrationRepository registrations,
            String baseUri,
            Set<String> baseScopes,
            String extraScope
    ) {

        if (!ALLOWED_SCOPES.contains(extraScope)) {

            throw new IllegalArgumentException(
                    "Unsupported GitHub scope: " + extraScope
            );
        }

        DefaultOAuth2AuthorizationRequestResolver resolver =
                new DefaultOAuth2AuthorizationRequestResolver(
                        registrations,
                        baseUri
                );

        // Preserve the existing ClientRegistration scopes.
        Set<String> scopes = new LinkedHashSet<>(baseScopes);

        scopes.add(extraScope);

        Set<String> frozenScopes = Set.copyOf(scopes);

        /*
         * PKCE runs first. Then the final scope set is applied.
         *
         * This preserves the PKCE customizer while adding only
         * the permitted GitHub write scope.
         */
        resolver.setAuthorizationRequestCustomizer(
                OAuth2AuthorizationRequestCustomizers.withPkce()
                        .andThen(builder -> builder.scopes(frozenScopes))
        );

        return resolver;
    }

    // ------------------------------------------------------------------
    // Standard PKCE resolver
    // ------------------------------------------------------------------

    private static DefaultOAuth2AuthorizationRequestResolver withPkce(
            DefaultOAuth2AuthorizationRequestResolver resolver
    ) {

        resolver.setAuthorizationRequestCustomizer(
                OAuth2AuthorizationRequestCustomizers.withPkce()
        );

        return resolver;
    }

    // ------------------------------------------------------------------
    // Base URI validation
    // ------------------------------------------------------------------

    private static String normalizeBaseUri(String baseUri) {

        if (baseUri == null || baseUri.isBlank()) {

            throw new IllegalArgumentException(
                    "OAuth2 authorization base URI is required"
            );
        }

        String normalized = baseUri.strip();

        while (normalized.endsWith("/")
                && normalized.length() > 1) {

            normalized = normalized.substring(
                    0,
                    normalized.length() - 1
            );
        }

        return normalized;
    }
}
package io.github.syedayan990.codesentinel.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

import java.io.IOException;

/**
 * GitHub sign-in failed (the person pressed Cancel on GitHub, the state check failed, GitHub was unreachable...).
 * The browser goes back to the frontend sign-in page with a fixed error code; nothing from GitHub's error is echoed.
 */
public final class OAuth2LoginFailureHandler implements AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(OAuth2LoginFailureHandler.class);

    private final LoginRedirects redirects;

    public OAuth2LoginFailureHandler(LoginRedirects redirects) {
        this.redirects = redirects;
    }

    @Override
    public void onAuthenticationFailure(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException exception
    ) throws IOException {
        String oauthError = exception instanceof OAuth2AuthenticationException e && e.getError() != null
                ? e.getError().getErrorCode()
                : null;
        boolean denied = "access_denied".equals(oauthError);
        // The OAuth error code is a fixed RFC 6749 value; the description is not logged.
        log.info("GitHub sign-in failed oauthError={} errorType={}", oauthError, exception.getClass().getSimpleName());

        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.sendRedirect(redirects.errorUrl(denied ? LoginRedirects.ERROR_DENIED : LoginRedirects.ERROR_FAILED));
    }
}

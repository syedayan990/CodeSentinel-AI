package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.common.ApiException;
import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * Indicates that the user's stored GitHub OAuth token does not have
 * sufficient permissions for the requested repository write.
 *
 * <p>Returns HTTP 409 with the required GitHub scope and the
 * authorization URL. The user opens that URL, grants permission,
 * and retries the same approval decision.
 */
public class ScopeUpgradeRequiredException extends ApiException {

    public static final String CODE = "SCOPE_UPGRADE_REQUIRED";

    private final String requiredScope;
    private final String upgradeUrl;

    public ScopeUpgradeRequiredException(
            String requiredScope,
            String upgradeUrl
    ) {

        super(
                HttpStatus.CONFLICT,
                CODE,
                "GitHub write permission (" + validateScope(requiredScope)
                        + ") is required. Open the upgrade URL provided in this response, "
                        + "grant permission, and retry the approval request."
        );

        this.requiredScope = requiredScope;
        this.upgradeUrl = validateUrl(upgradeUrl);
    }

    public String getRequiredScope() {
        return requiredScope;
    }

    public String getUpgradeUrl() {
        return upgradeUrl;
    }

    private static String validateScope(String scope) {

        if (!"public_repo".equals(scope) && !"repo".equals(scope)) {
            throw new IllegalArgumentException(
                    "Unsupported GitHub scope."
            );
        }

        return scope;
    }

    private static String validateUrl(String url) {

        if (url == null || url.isBlank() || url.length() > 2048) {
            throw new IllegalArgumentException(
                    "A valid scope upgrade URL is required."
            );
        }

        return url;
    }
}
package io.github.syedayan990.codesentinel.budget;

import io.github.syedayan990.codesentinel.common.ApiException;
import org.springframework.http.HttpStatus;

/**
 * The shared budget store (Redis) could not account for a model call, so the call is refused (fail closed).
 * Rendered as 503 {@code TOKEN_BUDGET_UNAVAILABLE}. The message never carries the cause: driver messages can
 * contain host names or credentials.
 */
public class BudgetUnavailableException extends ApiException {

    public static final String CODE = "TOKEN_BUDGET_UNAVAILABLE";
    public static final String MESSAGE =
            "AI usage accounting is temporarily unavailable, so no AI call was made. Please try again shortly.";

    public BudgetUnavailableException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, CODE, MESSAGE);
    }
}


package io.github.syedayan990.codesentinel.common;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log =
            LoggerFactory.getLogger(GlobalExceptionHandler.class);

    // Common ProblemDetail response
    private ProblemDetail createProblem(
            HttpStatusCode status,
            String detail,
            String code
    ) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(code);
        pd.setProperty("code", code);
        return pd;
    }

    // 1. Custom API Exception
    @ExceptionHandler(ApiException.class)
    public ProblemDetail handleApiException(ApiException ex) {
        return createProblem(
                ex.getStatus(),
                ex.getMessage(),
                ex.getCode()
        );
    }

    // 1b. Rate limit exceeded: 429 with Retry-After
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ProblemDetail> handleRateLimitExceeded(
            RateLimitExceededException ex
    ) {
        ProblemDetail pd = createProblem(
                ex.getStatus(),
                ex.getMessage(),
                ex.getCode()
        );
        pd.setProperty("retryAfterSeconds", ex.getRetryAfterSeconds());

        return ResponseEntity.status(ex.getStatus())
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()))
                .body(pd);
    }

    // 2. Request validation errors (@Valid)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationException(
            MethodArgumentNotValidException ex
    ) {
        ProblemDetail pd = createProblem(
                HttpStatus.BAD_REQUEST,
                "Request validation failed",
                "VALIDATION_ERROR"
        );

        List<Map<String, String>> errors =
                ex.getBindingResult().getFieldErrors().stream()
                        .map(error -> Map.of(
                                "field", error.getField(),
                                "message", Objects.requireNonNullElse(
                                        error.getDefaultMessage(),
                                        "Invalid value"
                                )
                        ))
                        .toList();

        pd.setProperty("errors", errors);
        return pd;
    }

    // 3. Constraint validation errors
    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail handleConstraintViolation(
            ConstraintViolationException ex
    ) {
        ProblemDetail pd = createProblem(
                HttpStatus.BAD_REQUEST,
                "Constraint validation failed",
                "CONSTRAINT_VIOLATION"
        );

        List<String> errors = ex.getConstraintViolations()
                .stream()
                .map(violation ->
                        violation.getPropertyPath() + ": "
                                + violation.getMessage()
                )
                .toList();

        pd.setProperty("errors", errors);
        return pd;
    }

    // 4. Invalid or malformed JSON request
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail handleInvalidJson(
            HttpMessageNotReadableException ex
    ) {
        return createProblem(
                HttpStatus.BAD_REQUEST,
                "Request body is missing or contains invalid JSON",
                "INVALID_REQUEST_BODY"
        );
    }

    // 5. Database constraint violations
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDatabaseException(
            DataIntegrityViolationException ex
    ) {
        return createProblem(
                HttpStatus.CONFLICT,
                "Database constraint violation. Resource may already exist.",
                "DATABASE_CONFLICT"
        );
    }

    // 6. Unexpected exceptions
    // The only multipart endpoint is the image read, so an oversized upload is an oversized image.
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail handleUploadTooLarge(MaxUploadSizeExceededException ex) {
        return createProblem(
                HttpStatus.PAYLOAD_TOO_LARGE,
                "The image is larger than 4 MB. Use a smaller image.",
                "IMAGE_TOO_LARGE"
        );
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralException(Exception ex) {

        log.error("Unexpected error occurred", ex);

        return createProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected error occurred",
                "INTERNAL_SERVER_ERROR"
        );
    }
}

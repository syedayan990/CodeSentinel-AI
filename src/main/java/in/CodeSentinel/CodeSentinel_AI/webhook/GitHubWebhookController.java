package in.CodeSentinel.CodeSentinel_AI.webhook;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Part 11: POST /api/webhooks/github.
 * <p>
 * GitHub cannot send a JWT. The HMAC signature is the authentication
 * mechanism, so it is verified against the exact raw request bytes.
 * <p>
 * Processing order:
 * 1. 503 when no webhook secret is configured.
 * 2. 413 when the request body exceeds the configured limit.
 * 3. 401 when the HMAC signature is missing or invalid.
 * 4. 400 when required GitHub headers are missing or malformed.
 * 5. 415 when the content type is not application/json.
 * 6. Delegate the verified delivery to GitHubWebhookService.
 * <p>
 * The delivery ID itself is not covered by the signature.
 * A replay using a different delivery ID is still safe because
 * incremental indexing compares against the currently indexed commit.
 */
@RestController
@RequestMapping("/api/webhooks")
public class GitHubWebhookController {

    private static final Logger log =
            LoggerFactory.getLogger(GitHubWebhookController.class);

    private static final Pattern DELIVERY_ID =
            Pattern.compile("^[A-Za-z0-9-]{1,100}$");

    private static final Pattern EVENT =
            Pattern.compile("^[a-z_]{1,50}$");

    private final WebhookProperties props;
    private final GitHubWebhookService service;

    public GitHubWebhookController(
            WebhookProperties props,
            GitHubWebhookService service
    ) {
        this.props = props;
        this.service = service;
    }

    @PostMapping("/github")
    public ResponseEntity<Map<String, Object>> receive(
            HttpServletRequest request,
            @RequestHeader(value = "X-GitHub-Event", required = false)
            String event,
            @RequestHeader(value = "X-GitHub-Delivery", required = false)
            String deliveryId,
            @RequestHeader(value = "X-Hub-Signature-256", required = false)
            String signature
    ) throws IOException {

        // Reject requests when the webhook secret is not configured.
        if (!props.configured()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "WEBHOOK_NOT_CONFIGURED",
                    "Webhooks are not configured on this server."
            );
        }

        // Read the exact request bytes with a hard size limit.
        byte[] body = readCapped(
                request,
                props.maxPayloadBytes()
        );

        // Verify the HMAC before parsing or processing the payload.
        if (!WebhookSignature.valid(
                props.secret(),
                body,
                signature
        )) {

            log.warn(
                    "Rejected webhook with {} signature (delivery {})",
                    signature == null ? "no" : "an invalid",
                    deliveryId == null ? "-" : cutForLog(deliveryId)
            );

            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "INVALID_SIGNATURE",
                    "The webhook signature is missing or does not match."
            );
        }

        // Validate required GitHub headers.
        if (deliveryId == null
                || !DELIVERY_ID.matcher(deliveryId).matches()
                || event == null
                || !EVENT.matcher(event).matches()) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_WEBHOOK_HEADERS",
                    "X-GitHub-Event and X-GitHub-Delivery are required."
            );
        }

        // Require the exact application/json media type.
        if (!isJsonContentType(request.getContentType())) {

            throw new ApiException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "UNSUPPORTED_WEBHOOK_CONTENT_TYPE",
                    "Set the webhook content type to application/json."
            );
        }

        // Process only after the request has passed verification.
        GitHubWebhookService.Result result =
                service.handle(deliveryId, event, body);

        Map<String, Object> response = new LinkedHashMap<>();

        response.put("status", result.status());
        response.put("reason", result.reason());
        response.put("jobs", result.jobs());
        response.put("deferred", result.deferred());

        return ResponseEntity
                .status(result.httpStatus())
                .body(response);
    }

    /**
     * Checks that the supplied content type is exactly application/json.
     * <p>
     * Parameters such as charset=UTF-8 are allowed.
     * Wildcard types and other JSON-like media types are rejected.
     * Malformed content-type values return false.
     */
    private static boolean isJsonContentType(String contentType) {

        if (contentType == null || contentType.isBlank()) {
            return false;
        }

        try {

            MediaType parsed =
                    MediaType.parseMediaType(contentType);

            return MediaType.APPLICATION_JSON.getType()
                    .equalsIgnoreCase(parsed.getType())

                    && MediaType.APPLICATION_JSON.getSubtype()
                    .equalsIgnoreCase(parsed.getSubtype());

        } catch (InvalidMediaTypeException e) {

            return false;
        }
    }

    /**
     * Reads the request body while refusing payloads larger than max.
     * <p>
     * Even when Content-Length is unavailable, no more than max + 1
     * bytes are read into memory.
     */
    static byte[] readCapped(
            HttpServletRequest request,
            int max
    ) throws IOException {

        long declaredLength =
                request.getContentLengthLong();

        if (declaredLength > max) {
            throw tooLarge();
        }

        try (InputStream in = request.getInputStream()) {

            byte[] body = in.readNBytes(max + 1);

            if (body.length > max) {
                throw tooLarge();
            }

            return body;
        }
    }

    private static ApiException tooLarge() {

        return new ApiException(
                HttpStatus.valueOf(413),
                "WEBHOOK_PAYLOAD_TOO_LARGE",
                "The webhook payload is too large."
        );
    }

    /**
     * Sanitizes the delivery ID before writing it to logs.
     * Never logs the signature or webhook secret.
     */
    private static String cutForLog(String value) {

        String safe = value.replaceAll(
                "[^A-Za-z0-9-]",
                "?"
        );

        return safe.length() > 40
                ? safe.substring(0, 40)
                : safe;
    }
}
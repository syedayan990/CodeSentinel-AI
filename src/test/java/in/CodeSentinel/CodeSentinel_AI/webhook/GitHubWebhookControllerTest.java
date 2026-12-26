package in.CodeSentinel.CodeSentinel_AI.webhook;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Part 11: POST /api/webhooks/github, called directly with a mock servlet request and a mocked service.
 * No Spring context, database, Redis or network.
 */
@ExtendWith(MockitoExtension.class)
class GitHubWebhookControllerTest {

    /** Test-only secret; never a real one. */
    private static final String SECRET = "unit-test-webhook-secret-0123456789";
    private static final String DELIVERY = "72d3162e-cc78-11e3-81ab-4c9367dc0958";
    private static final byte[] BODY =
            "{\"zen\":\"Keep it logically awesome.\",\"hook_id\":1}".getBytes(StandardCharsets.UTF_8);

    @Mock
    private GitHubWebhookService service;

    private GitHubWebhookController controller;

    @BeforeEach
    void setUp() {
        controller = new GitHubWebhookController(new WebhookProperties(SECRET, 1024, null, null), service);
    }

    private static MockHttpServletRequest request(byte[] body, String contentType) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/webhooks/github");
        r.setContent(body);
        if (contentType != null) {
            r.setContentType(contentType);
        }
        return r;
    }

    private static String sign(byte[] body) {
        return WebhookSignature.sign(SECRET, body);
    }

    private static ApiException apiError(ThrowingCall call) {
        try {
            call.run();
        } catch (ApiException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError("Expected ApiException, got " + e, e);
        }
        throw new AssertionError("Expected ApiException");
    }

    @FunctionalInterface
    interface ThrowingCall {
        void run() throws Exception;
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void aValidlySignedDeliveryIsPassedOnWithTheExactBytesAndMapped() throws Exception {
        when(service.handle(eq(DELIVERY), eq("push"), any()))
                .thenReturn(new GitHubWebhookService.Result(HttpStatus.ACCEPTED, "queued", "incremental re-index", 1, 0));

        ResponseEntity<Map<String, Object>> resp = controller.receive(
                request(BODY, "application/json"), "push", DELIVERY, sign(BODY));

        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        verify(service).handle(eq(DELIVERY), eq("push"), bytes.capture());
        assertThat(bytes.getValue()).isEqualTo(BODY);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getBody()).containsExactly(
                Map.entry("status", "queued"),
                Map.entry("reason", "incremental re-index"),
                Map.entry("jobs", 1),
                Map.entry("deferred", 0));
    }

    @Test
    void pingIsDelegatedAndAnsweredWith200() throws Exception {
        when(service.handle(eq(DELIVERY), eq("ping"), any()))
                .thenReturn(GitHubWebhookService.Result.ignored("ping"));

        ResponseEntity<Map<String, Object>> resp = controller.receive(
                request(BODY, "application/json; charset=utf-8"), "ping", DELIVERY, sign(BODY));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).containsEntry("status", "ignored").containsEntry("reason", "ping");
    }

    // ------------------------------------------------------------------ configuration and size

    @Test
    void withoutASecretEveryDeliveryIsRefusedWith503() {
        GitHubWebhookController unconfigured =
                new GitHubWebhookController(new WebhookProperties("", null, null, null), service);

        ApiException e = apiError(() -> unconfigured.receive(
                request(BODY, "application/json"), "push", DELIVERY, sign(BODY)));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.getCode()).isEqualTo("WEBHOOK_NOT_CONFIGURED");
        verifyNoInteractions(service);
    }

    @Test
    void aBodyOverTheLimitIsRefusedWith413BeforeTheSignatureIsChecked() {
        byte[] big = new byte[1025];

        ApiException e = apiError(() -> controller.receive(
                request(big, "application/json"), "push", DELIVERY, "sha256=" + "0".repeat(64)));

        assertThat(e.getStatus().value()).isEqualTo(413);
        assertThat(e.getCode()).isEqualTo("WEBHOOK_PAYLOAD_TOO_LARGE");
        verifyNoInteractions(service);
    }

    @Test
    void aBodyWithoutContentLengthIsStillCappedWhileReading() {
        byte[] big = new byte[1025];
        MockHttpServletRequest chunked = new MockHttpServletRequest("POST", "/api/webhooks/github") {
            @Override
            public long getContentLengthLong() {
                return -1; // e.g. chunked transfer encoding
            }
        };
        chunked.setContent(big);

        ApiException e = apiError(() -> GitHubWebhookController.readCapped(chunked, 1024));

        assertThat(e.getStatus().value()).isEqualTo(413);
    }

    @Test
    void aBodyExactlyAtTheLimitIsAccepted() throws Exception {
        byte[] exact = new byte[1024];

        assertThat(GitHubWebhookController.readCapped(request(exact, "application/json"), 1024)).hasSize(1024);
    }

    // ------------------------------------------------------------------ signature

    @Test
    void aMissingSignatureIsRefusedWith401() {
        ApiException e = apiError(() -> controller.receive(request(BODY, "application/json"), "push", DELIVERY, null));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(e.getCode()).isEqualTo("INVALID_SIGNATURE");
        verifyNoInteractions(service);
    }

    @Test
    void aSignatureMadeWithAnotherSecretIsRefusedWith401() {
        String forged = WebhookSignature.sign("another-secret-of-enough-length", BODY);

        ApiException e = apiError(() -> controller.receive(request(BODY, "application/json"), "push", DELIVERY, forged));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(service);
    }

    @Test
    void aTamperedBodyIsRefusedWith401() {
        String signatureOfOriginal = sign(BODY);
        byte[] tampered = "{\"zen\":\"Keep it logically awesome!\",\"hook_id\":1}".getBytes(StandardCharsets.UTF_8);

        ApiException e = apiError(() -> controller.receive(
                request(tampered, "application/json"), "push", DELIVERY, signatureOfOriginal));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(service);
    }

    @Test
    void theSignatureIsCheckedBeforeTheHeaders() {
        // Unsigned requests learn nothing about which headers are expected.
        ApiException e = apiError(() -> controller.receive(request(BODY, "text/plain"), null, null, "sha256=bad"));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ------------------------------------------------------------------ headers and content type

    @Test
    void missingOrMalformedGitHubHeadersAreRefusedWith400() {
        String sig = sign(BODY);
        String[][] cases = {
                {"push", null},
                {null, DELIVERY},
                {"push", "has spaces"},
                {"push", "x".repeat(101)},
                {"Push", DELIVERY},
                {"push;drop", DELIVERY},
                {"", DELIVERY},
        };
        for (String[] c : cases) {
            ApiException e = apiError(() -> controller.receive(request(BODY, "application/json"), c[0], c[1], sig));
            assertThat(e.getStatus()).as("event=%s delivery=%s", c[0], c[1]).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getCode()).isEqualTo("INVALID_WEBHOOK_HEADERS");
        }
        verifyNoInteractions(service);
    }

    @Test
    void onlyApplicationJsonIsAccepted() {
        String sig = sign(BODY);
        for (String type : new String[]{null, "", "application/x-www-form-urlencoded", "text/plain",
                "application/vnd.github+json", "*/*", "not a media type"}) {
            ApiException e = apiError(() -> controller.receive(request(BODY, type), "push", DELIVERY, sig));
            assertThat(e.getStatus()).as("content type %s", type).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            assertThat(e.getCode()).isEqualTo("UNSUPPORTED_WEBHOOK_CONTENT_TYPE");
        }
        verifyNoInteractions(service);
    }

    @Test
    void serviceErrorsPropagateUnchanged() {
        ApiException fromService = new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "bad");
        when(service.handle(eq(DELIVERY), eq("push"), any())).thenThrow(fromService);

        assertThatThrownBy(() -> controller.receive(request(BODY, "application/json"), "push", DELIVERY, sign(BODY)))
                .isSameAs(fromService);
    }
}

package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * Controller + exception-mapping unit tests without a Spring context.
 * The JWT is a locally constructed object (never signed or sent anywhere);
 * HTTP-level authentication (401 without token) is covered by manual steps.
 */
@ExtendWith(MockitoExtension.class)
class IndexingControllerTest {

    @Mock
    private IndexingService indexingService;

    private static Jwt jwtFor(String subject) {
        return Jwt.withTokenValue("unit-test-placeholder")
                .header("alg", "none")
                .subject(subject)
                .build();
    }

    private static IndexJob job(long id, long repoId, long userId) {
        IndexJob j = new IndexJob(repoId, userId);
        ReflectionTestUtils.setField(j, "id", id);
        return j;
    }

    @Test
    void startIndexingUsesJwtSubjectAsUserAndReturns202WithLocation() {
        IndexingController controller = new IndexingController(indexingService);
        when(indexingService.startIndexing(7L, 1L)).thenReturn(job(10L, 1L, 7L));

        ResponseEntity<IndexJobResponse> resp = controller.startIndexing(jwtFor("7"), 1L);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resp.getHeaders().getLocation()).isEqualTo(URI.create("/api/index-jobs/10"));
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().id()).isEqualTo(10L);
        assertThat(resp.getBody().status()).isEqualTo("QUEUED");
    }

    @Test
    void getJobUsesJwtSubjectAsUser() {
        IndexingController controller = new IndexingController(indexingService);
        when(indexingService.getJob(7L, 10L)).thenReturn(job(10L, 1L, 7L));

        IndexJobResponse r = controller.getJob(jwtFor("7"), 10L);

        assertThat(r.id()).isEqualTo(10L);
        assertThat(r.repoId()).isEqualTo(1L);
    }

    @Test
    void ownershipErrorFromServicePropagates() {
        IndexingController controller = new IndexingController(indexingService);
        when(indexingService.getJob(99L, 10L)).thenThrow(
                new ApiException(HttpStatus.NOT_FOUND, "INDEX_JOB_NOT_FOUND", "Index job not found."));

        assertThatThrownBy(() -> controller.getJob(jwtFor("99"), 10L))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INDEX_JOB_NOT_FOUND");
    }

    @Test
    void nonNumericSubjectIsRejected() {
        IndexingController controller = new IndexingController(indexingService);

        assertThatThrownBy(() -> controller.getJob(jwtFor("not-a-number"), 10L))
                .isInstanceOf(NumberFormatException.class);
    }

    @Test
    void exceptionHandlerMapsApiExceptionsToProblemDetail() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        ProblemDetail conflict = handler.handleApiException(new ApiException(
                HttpStatus.CONFLICT, "INDEX_JOB_ALREADY_ACTIVE", "busy"));
        assertThat(conflict.getStatus()).isEqualTo(409);
        assertThat(conflict.getTitle()).isEqualTo("INDEX_JOB_ALREADY_ACTIVE");
        assertThat(conflict.getProperties()).containsEntry("code", "INDEX_JOB_ALREADY_ACTIVE");

        ProblemDetail notFound = handler.handleApiException(new ApiException(
                HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));
        assertThat(notFound.getStatus()).isEqualTo(404);
        assertThat(notFound.getProperties()).containsEntry("code", "REPO_NOT_FOUND");

        ProblemDetail unavailable = handler.handleApiException(new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "QUEUE_UNAVAILABLE", "down"));
        assertThat(unavailable.getStatus()).isEqualTo(503);
    }

    @Test
    void exceptionHandlerHidesUnexpectedErrorDetails() {
        ProblemDetail pd = new GlobalExceptionHandler()
                .handleGeneralException(new NumberFormatException("For input string: \"x\""));

        assertThat(pd.getStatus()).isEqualTo(500);
        assertThat(pd.getDetail()).isEqualTo("An unexpected error occurred");
    }
}

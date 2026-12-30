package io.github.syedayan990.codesentinel.webhook;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.indexing.IndexJob;
import io.github.syedayan990.codesentinel.indexing.IndexingService;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import io.github.syedayan990.codesentinel.webhook.WebhookDeliveryRepository.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Processing of verified deliveries, with the delivery table, repositories and indexing mocked.
 * No database, Redis or network.
 */
@ExtendWith(MockitoExtension.class)
class GitHubWebhookServiceTest {

    private static final String DELIVERY = "d-1";
    private static final long GITHUB_ID = 555L;
    private static final String FULL_NAME = "owner/name";
    private static final String MAIN = "refs/heads/main";
    private static final String INDEXED = "a".repeat(40);
    private static final String AFTER = "b".repeat(40);

    @Mock private WebhookDeliveryRepository deliveries;
    @Mock private RepoRepository repos;
    @Mock private IndexingService indexing;

    private GitHubWebhookService service;

    @BeforeEach
    void setUp() {
        service = new GitHubWebhookService(deliveries, repos, indexing, JsonMapper.builder().build());
    }

    // ---------------------------------------------------------------- helpers

    private static byte[] push(String ref, String after) {
        return ("{\"ref\":\"" + ref + "\",\"after\":\"" + after + "\",\"repository\":{\"id\":" + GITHUB_ID
                + ",\"full_name\":\"" + FULL_NAME + "\"}}").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static Repo repo(long id, long userId, String defaultBranch, String indexedSha) {
        Repo r = new Repo(userId, GITHUB_ID, FULL_NAME, defaultBranch, false);
        ReflectionTestUtils.setField(r, "id", id);
        if (indexedSha != null) {
            r.markReady(indexedSha);
        }
        return r;
    }

    private static IndexJob job(long id, Repo r) {
        IndexJob j = IndexJob.incremental(r.getId(), r.getUserId(), r.getLastIndexedSha());
        ReflectionTestUtils.setField(j, "id", id);
        return j;
    }

    private void claimed() {
        when(deliveries.claim(eq(DELIVERY), anyString(), any(), any(), any(), any())).thenReturn(true);
    }

    // ---------------------------------------------------------------- payload and claim

    @Test
    void invalidJsonIs400AndNothingIsClaimed() {
        for (String body : new String[]{"not json", "{\"ref\":", ""}) {
            assertThatThrownBy(() -> service.handle(DELIVERY, "push", bytes(body)))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(e.getCode()).isEqualTo("INVALID_PAYLOAD");
                    });
        }
        verifyNoInteractions(deliveries, repos, indexing);
    }

    @Test
    void aJsonValueThatIsNotAnObjectIs400() {
        for (String body : new String[]{"[]", "\"x\"", "42", "null"}) {
            assertThatThrownBy(() -> service.handle(DELIVERY, "push", bytes(body)))
                    .isInstanceOf(ApiException.class);
        }
        verifyNoInteractions(deliveries, repos, indexing);
    }

    @Test
    void theClaimRecordsOnlyRoutingFacts() {
        claimed();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of());

        service.handle(DELIVERY, "push", push(MAIN, AFTER));

        verify(deliveries).claim(DELIVERY, "push", GITHUB_ID, FULL_NAME, MAIN, AFTER);
    }

    @Test
    void aDuplicateDeliveryIsAnsweredWithoutAnyWork() {
        when(deliveries.claim(any(), any(), any(), any(), any(), any())).thenReturn(false);

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.httpStatus()).isEqualTo(HttpStatus.OK);
        assertThat(r.status()).isEqualTo("duplicate");
        verify(deliveries, never()).finish(any(), any(), any(), anyList(), anyList());
        verifyNoInteractions(repos, indexing);
    }

    // ---------------------------------------------------------------- events

    @Test
    void pingIsIgnoredAndRecorded() {
        claimed();

        GitHubWebhookService.Result r = service.handle(DELIVERY, "ping", bytes("{\"zen\":\"z\",\"hook_id\":1}"));

        assertThat(r.httpStatus()).isEqualTo(HttpStatus.OK);
        assertThat(r.status()).isEqualTo("ignored");
        assertThat(r.reason()).isEqualTo("ping");
        verify(deliveries).finish(DELIVERY, Status.IGNORED, "ping", List.of(), List.of());
        verifyNoInteractions(repos, indexing);
    }

    @Test
    void unsupportedEventsAreIgnoredAndRecorded() {
        claimed();

        GitHubWebhookService.Result r = service.handle(DELIVERY, "issues", push(MAIN, AFTER));

        assertThat(r.status()).isEqualTo("ignored");
        assertThat(r.reason()).isEqualTo("event not handled");
        verify(deliveries).finish(DELIVERY, Status.IGNORED, "event not handled", List.of(), List.of());
        verifyNoInteractions(repos, indexing);
    }

    // ---------------------------------------------------------------- pushes that start nothing

    @Test
    void branchDeletionAndTagPushesAreIgnored() {
        claimed();

        assertThat(service.handle(DELIVERY, "push", push(MAIN, "0".repeat(40))).reason()).isEqualTo("branch deleted");
        assertThat(service.handle(DELIVERY, "push",
                bytes("{\"ref\":\"refs/heads/main\",\"deleted\":true,\"repository\":{\"id\":555}}")).reason())
                .isEqualTo("branch deleted");
        assertThat(service.handle(DELIVERY, "push", push("refs/tags/v1", AFTER)).reason()).isEqualTo("not a branch push");
        assertThat(service.handle(DELIVERY, "push", bytes("{\"after\":\"" + AFTER + "\",\"repository\":{\"id\":555}}"))
                .reason()).isEqualTo("not a branch push");
        verifyNoInteractions(repos, indexing);
    }

    @Test
    void anInvalidRepositoryIdIsIgnored() {
        claimed();
        for (String id : new String[]{"-1", "0", "1.5", "\"555\"", "null", "99999999999999999999"}) {
            GitHubWebhookService.Result r = service.handle(DELIVERY, "push",
                    bytes("{\"ref\":\"" + MAIN + "\",\"after\":\"" + AFTER + "\",\"repository\":{\"id\":" + id + "}}"));
            assertThat(r.reason()).as("id %s", id).isEqualTo("no valid repository id");
        }
        verify(deliveries, org.mockito.Mockito.atLeastOnce())
                .claim(eq(DELIVERY), eq("push"), isNull(), isNull(), eq(MAIN), eq(AFTER));
        verifyNoInteractions(repos, indexing);
    }

    @Test
    void aDisconnectedRepositoryIgnoresPushes() {
        // A disconnected repository is treated as not connected; no job is queued
        claimed();
        Repo disconnected = repo(1, 7, "main", INDEXED);
        disconnected.disconnect();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(disconnected));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.status()).isEqualTo("ignored");
        assertThat(r.reason()).isEqualTo("repository not connected");
        verifyNoInteractions(indexing);
    }

    @Test
    void anUnconnectedRepositoryIsIgnored() {
        claimed();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of());

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.status()).isEqualTo("ignored");
        assertThat(r.reason()).isEqualTo("repository not connected");
        verifyNoInteractions(indexing);
    }

    @Test
    void aPushToAnotherBranchIsIgnored() {
        claimed();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(repo(1, 7, "main", INDEXED)));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push("refs/heads/patch-1", AFTER));

        assertThat(r.status()).isEqualTo("ignored");
        assertThat(r.reason()).isEqualTo("not the default branch");
        verify(deliveries).finish(DELIVERY, Status.IGNORED, "not the default branch", List.of(), List.of());
        verifyNoInteractions(indexing);
    }

    @Test
    void aBranchWhoseNameOnlyStartsLikeTheDefaultIsNotTheDefault() {
        claimed();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(repo(1, 7, "main", INDEXED)));

        assertThat(service.handle(DELIVERY, "push", push("refs/heads/main-old", AFTER)).reason())
                .isEqualTo("not the default branch");
        verifyNoInteractions(indexing);
    }

    @Test
    void aRepositoryThatWasNeverIndexedIsLeftToTheManualFirstIndex() {
        claimed();
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(repo(1, 7, "main", null)));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.reason()).isEqualTo("repository not indexed yet");
        verifyNoInteractions(indexing);
    }

    // ---------------------------------------------------------------- pushes that start jobs

    @Test
    void aPushToTheDefaultBranchOfAnIndexedRepositoryQueuesAnIncrementalJob() {
        claimed();
        Repo r1 = repo(1, 7, "main", INDEXED);
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.of(job(8, r1)));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.httpStatus()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.status()).isEqualTo("queued");
        assertThat(r.reason()).isEqualTo("incremental re-index");
        assertThat(r.jobs()).isEqualTo(1);
        assertThat(r.deferred()).isZero();
        verify(deliveries).finish(DELIVERY, Status.QUEUED, "incremental re-index", List.of(8L), List.of());
    }

    @Test
    void anActiveJobDefersTheRepositoryForTheSweeper() {
        claimed();
        Repo r1 = repo(1, 7, "main", INDEXED);
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.empty());

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.httpStatus()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.status()).isEqualTo("deferred");
        assertThat(r.jobs()).isZero();
        assertThat(r.deferred()).isEqualTo(1);
        verify(deliveries).finish(eq(DELIVERY), eq(Status.DEFERRED), anyString(), eq(List.of()), eq(List.of(1L)));
    }

    @Test
    void everyConnectionIsHandledIndependently() {
        claimed();
        Repo queued = repo(1, 7, "main", INDEXED);
        Repo busy = repo(2, 8, "main", INDEXED);
        Repo queueDown = repo(3, 9, "main", INDEXED);
        Repo otherDefault = repo(4, 10, "develop", INDEXED);
        Repo neverIndexed = repo(5, 11, "main", null);
        when(repos.findAllByGithubRepoId(GITHUB_ID))
                .thenReturn(List.of(queued, busy, queueDown, otherDefault, neverIndexed));
        when(indexing.startIncremental(queued)).thenReturn(Optional.of(job(20, queued)));
        when(indexing.startIncremental(busy)).thenReturn(Optional.empty());
        when(indexing.startIncremental(queueDown)).thenThrow(
                new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "QUEUE_UNAVAILABLE", "down"));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.status()).isEqualTo("deferred");
        assertThat(r.jobs()).isEqualTo(1);
        assertThat(r.deferred()).isEqualTo(2);
        verify(deliveries).finish(eq(DELIVERY), eq(Status.DEFERRED), anyString(), eq(List.of(20L)), eq(List.of(2L, 3L)));
        verify(indexing, never()).startIncremental(otherDefault);
        verify(indexing, never()).startIncremental(neverIndexed);
    }

    @Test
    void aStartedJobWithoutAnIdIsRetriedLaterRatherThanLost() {
        claimed();
        Repo r1 = repo(1, 7, "main", INDEXED);
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.of(IndexJob.incremental(1L, 7L, INDEXED)));

        GitHubWebhookService.Result r = service.handle(DELIVERY, "push", push(MAIN, AFTER));

        assertThat(r.status()).isEqualTo("deferred");
        verify(deliveries).finish(eq(DELIVERY), eq(Status.DEFERRED), anyString(), eq(List.of()), eq(List.of(1L)));
    }

    // ---------------------------------------------------------------- failures

    @Test
    void aProcessingFailureIsRecordedAsFailedAndRethrown() {
        claimed();
        IllegalStateException boom = new IllegalStateException("db down");
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenThrow(boom);

        assertThatThrownBy(() -> service.handle(DELIVERY, "push", push(MAIN, AFTER))).isSameAs(boom);

        // Only the exception type is stored, never its message.
        verify(deliveries).finish(DELIVERY, Status.FAILED, "IllegalStateException", List.of(), List.of());
    }

    @Test
    void ifRecordingFailedAlsoFailsTheOriginalErrorStillPropagates() {
        claimed();
        IllegalStateException boom = new IllegalStateException("db down");
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenThrow(boom);
        doThrow(new RuntimeException("still down")).when(deliveries)
                .finish(eq(DELIVERY), eq(Status.FAILED), any(), anyList(), anyList());

        assertThatThrownBy(() -> service.handle(DELIVERY, "push", push(MAIN, AFTER))).isSameAs(boom);
    }

    @Test
    void aFailureToRecordASuccessfulOutcomeIsNotTurnedIntoFailed() {
        // Jobs already exist: marking FAILED would let a redelivery queue them twice.
        claimed();
        Repo r1 = repo(1, 7, "main", INDEXED);
        when(repos.findAllByGithubRepoId(GITHUB_ID)).thenReturn(List.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.of(job(8, r1)));
        RuntimeException writeFailed = new RuntimeException("finish failed");
        doThrow(writeFailed).when(deliveries)
                .finish(DELIVERY, Status.QUEUED, "incremental re-index", List.of(8L), List.of());

        assertThatThrownBy(() -> service.handle(DELIVERY, "push", push(MAIN, AFTER))).isSameAs(writeFailed);

        verify(deliveries, never()).finish(eq(DELIVERY), eq(Status.FAILED), any(), anyList(), anyList());
    }
}

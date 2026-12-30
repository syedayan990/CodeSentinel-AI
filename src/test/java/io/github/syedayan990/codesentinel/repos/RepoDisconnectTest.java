package io.github.syedayan990.codesentinel.repos;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubRepo;
import io.github.syedayan990.codesentinel.indexing.IndexJob;
import io.github.syedayan990.codesentinel.indexing.IndexJobRepository;
import io.github.syedayan990.codesentinel.optimize.AnswerCache;
import io.github.syedayan990.codesentinel.rag.PermissionFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Iterator;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Soft disconnect, reconnect of the same row, the repository list (hidden + latest job), the
 * job history, and every repository-scoped gate answering 404 for a disconnected repository. Database and Redis are
 * mocks; the real transaction and the V13 constraint are covered by the opt-in Postgres IT.
 */
class RepoDisconnectTest {

    private static final long USER = 7L;
    private static final long REPO = 11L;
    private static final String SHA = "a".repeat(40);

    private final RepoRepository repos = mock(RepoRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final RepoDisconnectService service = new RepoDisconnectService(repos, jdbc, redis);

    private static Repo repo(long owner) {
        Repo r = new Repo(owner, 9001L, "octo/ledger", "main", false);
        ReflectionTestUtils.setField(r, "id", REPO);
        r.markReady(SHA);
        return r;
    }

    @SuppressWarnings("unchecked")
    private Cursor<String> cursor(String... keys) {
        Iterator<String> it = List.of(keys).iterator();
        Cursor<String> c = mock(Cursor.class);
        when(c.hasNext()).thenAnswer(inv -> it.hasNext());
        when(c.next()).thenAnswer(inv -> it.next());
        return c;
    }

    @Test
    void aDisconnectDeletesTheIndexedContentClearsTheShaAndKeepsAgentHistory() {
        Repo r = repo(USER);
        when(repos.findById(REPO)).thenReturn(Optional.of(r));
        when(jdbc.queryForObject(RepoDisconnectService.ACTIVE, Boolean.class, REPO, REPO)).thenReturn(false);
        Cursor<String> keys = cursor("k1", "k2");
        when(redis.scan(any(ScanOptions.class))).thenReturn(keys);

        service.disconnect(USER, REPO);

        InOrder order = inOrder(jdbc, repos);
        order.verify(jdbc).queryForList(RepoDisconnectService.LOCK, Long.class, REPO);
        order.verify(jdbc).queryForObject(RepoDisconnectService.ACTIVE, Boolean.class, REPO, REPO);
        for (String sql : RepoDisconnectService.DELETES) {
            order.verify(jdbc).update(sql, REPO);
        }
        order.verify(repos).save(r);
        assertThat(RepoDisconnectService.DELETES).containsExactly(
                "DELETE FROM code_chunks WHERE repo_id = ?", "DELETE FROM symbols WHERE repo_id = ?",
                "DELETE FROM answer_cache WHERE repo_id = ?", "DELETE FROM index_jobs WHERE repo_id = ?");
        assertThat(String.join(" ", RepoDisconnectService.DELETES))
                .doesNotContain("agent_runs", "approvals", "outbox", "audit_log");
        assertThat(r.getStatus()).isEqualTo(RepoStatus.DISCONNECTED);
        assertThat(r.getLastIndexedSha()).isNull();

        ArgumentCaptor<ScanOptions> scan = ArgumentCaptor.forClass(ScanOptions.class);
        verify(redis).scan(scan.capture());
        assertThat(scan.getValue().getPattern()).isEqualTo(AnswerCache.repoKeyPattern(REPO)).endsWith(":11:*");
        verify(redis).delete(List.of("k1", "k2"));
    }

    @Test
    void anActiveIndexJobOrAgentRunIs409AndNothingIsDeleted() {
        Repo r = repo(USER);
        when(repos.findById(REPO)).thenReturn(Optional.of(r));
        when(jdbc.queryForObject(RepoDisconnectService.ACTIVE, Boolean.class, REPO, REPO)).thenReturn(true);

        assertThatThrownBy(() -> service.disconnect(USER, REPO))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("REPO_BUSY"))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
        verify(repos, never()).save(any());
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        assertThat(RepoDisconnectService.ACTIVE).contains("'QUEUED', 'RUNNING'").contains("'EXECUTING'");
    }

    @Test
    void anotherUsersAnUnknownOrAnAlreadyDisconnectedRepositoryIs404() {
        when(repos.findById(REPO)).thenReturn(Optional.of(repo(8L)));
        assertThatThrownBy(() -> service.disconnect(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        when(repos.findById(REPO)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.disconnect(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        Repo gone = repo(USER);
        gone.disconnect();
        when(repos.findById(REPO)).thenReturn(Optional.of(gone));
        assertThatThrownBy(() -> service.disconnect(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void aRedisFailureAfterTheCommitIsSwallowed() {
        when(repos.findById(REPO)).thenReturn(Optional.of(repo(USER)));
        when(jdbc.queryForObject(RepoDisconnectService.ACTIVE, Boolean.class, REPO, REPO)).thenReturn(false);
        when(redis.scan(any(ScanOptions.class))).thenThrow(new IllegalStateException("redis down"));
        service.disconnect(USER, REPO);          // no exception
        verify(repos).save(any());
    }

    // ---------------------------------------------------------------- reconnect, list, history

    private final GitHubClient gitHub = mock(GitHubClient.class);
    private final RepoService repoService = new RepoService(repos, gitHub);

    @Test
    void reconnectingTheSameGitHubRepositoryReactivatesTheDisconnectedRow() {
        Repo old = repo(USER);
        old.disconnect();
        when(gitHub.getRepo(USER, "octo", "ledger-renamed")).thenReturn(
                new GitHubRepo(9001L, "octo/ledger-renamed", "trunk", true, null, null));
        when(repos.findByUserIdAndGithubRepoId(USER, 9001L)).thenReturn(Optional.of(old));
        when(repos.saveAndFlush(old)).thenReturn(old);

        Repo back = repoService.connect(USER, "octo/ledger-renamed");

        assertThat(back).isSameAs(old);
        assertThat(back.getId()).isEqualTo(REPO);
        assertThat(back.getStatus()).isEqualTo(RepoStatus.CONNECTED);
        assertThat(back.getLastIndexedSha()).isNull();
        assertThat(back.getFullName()).isEqualTo("octo/ledger-renamed");
        assertThat(back.getDefaultBranch()).isEqualTo("trunk");
        assertThat(back.isPrivate()).isTrue();
        verify(repos, never()).saveAndFlush(org.mockito.ArgumentMatchers.argThat(r -> r != old));
    }

    @Test
    void anActiveRowOfTheSameRepositoryIsStillAlreadyConnected() {
        when(gitHub.getRepo(USER, "octo", "ledger")).thenReturn(new GitHubRepo(9001L, "octo/ledger", "main", false, null, null));
        when(repos.findByUserIdAndGithubRepoId(USER, 9001L)).thenReturn(Optional.of(repo(USER)));
        assertThatThrownBy(() -> repoService.connect(USER, "octo/ledger"))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    private static Jwt jwt(long user) {
        return Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(user)).build();
    }

    @Test
    void theListHidesDisconnectedRepositoriesAndCarriesEachLatestJob() {
        Repo live = repo(USER);
        Repo gone = new Repo(USER, 9002L, "octo/old", "main", false);
        ReflectionTestUtils.setField(gone, "id", 12L);
        gone.disconnect();
        when(repos.findAllByUserIdOrderByCreatedAtDesc(USER)).thenReturn(List.of(live, gone));
        IndexJob job = new IndexJob(REPO, USER);
        job.setEmbeddingStats(118, 2, 300);
        IndexJobRepository jobs = mock(IndexJobRepository.class);
        when(jobs.findLatestForRepos(List.of(REPO))).thenReturn(List.of(job));
        RepoController controller = new RepoController(repoService, service, jobs);

        List<RepoResponse> list = controller.list(jwt(USER));

        assertThat(list).extracting(RepoResponse::id).containsExactly(REPO);
        assertThat(list.get(0).latestJob()).isNotNull();
        assertThat(list.get(0).latestJob().chunksReused()).isEqualTo(118);
    }

    @Test
    void jobHistoryIsNewestFirstPagedAndOwnerScoped() {
        Repo live = repo(USER);
        when(repos.findById(REPO)).thenReturn(Optional.of(live));
        IndexJobRepository jobs = mock(IndexJobRepository.class);
        when(jobs.findByRepoIdOrderByCreatedAtDescIdDesc(eq(REPO), any())).thenAnswer(inv ->
                new PageImpl<>(List.of(new IndexJob(REPO, USER)), inv.getArgument(1), 41));
        RepoController controller = new RepoController(repoService, service, jobs);

        PageResponse<?> page = controller.indexJobs(jwt(USER), REPO, 2, 20);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.total()).isEqualTo(41);
        verify(jobs).findByRepoIdOrderByCreatedAtDescIdDesc(REPO, PageRequest.of(2, 20));

        for (int[] bad : new int[][]{{-1, 20}, {0, 0}, {0, 51}}) {
            assertThatThrownBy(() -> controller.indexJobs(jwt(USER), REPO, bad[0], bad[1]))
                    .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_PAGE"));
        }
        assertThatThrownBy(() -> controller.indexJobs(jwt(8L), REPO, 0, 20))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        live.disconnect();
        assertThatThrownBy(() -> controller.indexJobs(jwt(USER), REPO, 0, 20))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    // ---------------------------------------------------------------- every repository-scoped gate is 404

    @Test
    void chatStreamAndMcpGateAnswers404ForADisconnectedRepository() {
        Repo r = repo(USER);
        r.disconnect();
        when(repos.findById(REPO)).thenReturn(Optional.of(r));
        assertThatThrownBy(() -> new PermissionFilter(repos).requireIndexedRepo(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void indexingAgentRunsApprovalsAndWebhooksSkipDisconnectedRepositories() throws Exception {
        Repo r = repo(USER);
        r.disconnect();
        when(repos.findById(REPO)).thenReturn(Optional.of(r));
        io.github.syedayan990.codesentinel.indexing.IndexingService indexing =
                new io.github.syedayan990.codesentinel.indexing.IndexingService(mock(IndexJobRepository.class), repos,
                        mock(io.github.syedayan990.codesentinel.indexing.IndexingQueue.class));
        assertThatThrownBy(() -> indexing.requireStartable(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> indexing.startIndexing(USER, REPO))
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        assertThat((String) ReflectionTestUtils.getField(
                io.github.syedayan990.codesentinel.agent.AgentRunRepository.class, "FIND_OWNED_REPO"))
                .contains("status <> 'DISCONNECTED'");
        assertThat((String) ReflectionTestUtils.getField(
                io.github.syedayan990.codesentinel.action.ApprovalRepository.class, "FIND"))
                .contains("r.status <> 'DISCONNECTED'");
    }
}

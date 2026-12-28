package in.CodeSentinel.CodeSentinel_AI.repos;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.optimize.AnswerCache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Phase K (decision 2): {@code DELETE /api/repos/{id}} is a SOFT disconnect, the same for every repository.
 *
 * <p>In ONE transaction: refuse (409 {@value #BUSY}) while an index job or an agent run of the repository is active,
 * else delete its {@code code_chunks}, {@code symbols}, {@code answer_cache} rows and {@code index_jobs}, clear
 * {@code last_indexed_sha} and set {@code DISCONNECTED}. {@code agent_runs}, {@code approvals}, {@code outbox} and
 * {@code audit_log} stay untouched (V5 / V7 keep agent history; their triggers forbid deleting it). After the commit
 * the repository's Redis answer-cache keys are removed, best effort. Nothing on GitHub is touched: CodeSentinel never
 * creates webhooks.
 */
@Service
public class RepoDisconnectService {

    private static final Logger log = LoggerFactory.getLogger(RepoDisconnectService.class);

    public static final String BUSY = "REPO_BUSY";

    static final String LOCK = "SELECT id FROM repos WHERE id = ? FOR UPDATE";
    public static final String ACTIVE = """
            SELECT EXISTS (SELECT 1 FROM index_jobs WHERE repo_id = ? AND status IN ('QUEUED', 'RUNNING'))
                OR EXISTS (SELECT 1 FROM agent_runs WHERE repo_id = ? AND status IN ('QUEUED', 'RUNNING', 'EXECUTING'))""";
    public static final List<String> DELETES = List.of(
            "DELETE FROM code_chunks WHERE repo_id = ?",
            "DELETE FROM symbols WHERE repo_id = ?",
            "DELETE FROM answer_cache WHERE repo_id = ?",
            "DELETE FROM index_jobs WHERE repo_id = ?");

    private final RepoRepository repos;
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public RepoDisconnectService(RepoRepository repos, JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.repos = repos;
        this.jdbc = jdbc;
        this.redis = redis;
    }

    /**
     * @throws ApiException 404 {@code REPO_NOT_FOUND} (unknown, foreign or already disconnected), 409 {@value #BUSY}
     */
    @Transactional
    public void disconnect(long userId, long repoId) {
        Repo repo = repos.findById(repoId)
                .filter(r -> Objects.equals(r.getUserId(), userId))
                .filter(r -> !r.isDisconnected())
                .orElseThrow(RepoDisconnectService::notFound);

        jdbc.queryForList(LOCK, Long.class, repoId);           // serializes with a concurrent disconnect / reconnect
        if (Boolean.TRUE.equals(jdbc.queryForObject(ACTIVE, Boolean.class, repoId, repoId))) {
            throw new ApiException(HttpStatus.CONFLICT, BUSY,
                    "This repository is being indexed or reviewed. Wait until that finishes, then disconnect it.");
        }
        int deleted = 0;
        for (String sql : DELETES) {
            deleted += jdbc.update(sql, repoId);
        }
        repo.disconnect();
        repos.save(repo);
        log.info("Repository disconnected userId={} repoId={} rowsDeleted={}", userId, repoId, deleted);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictCache(repoId);
                }
            });
        } else {
            evictCache(repoId);
        }
    }

    /** Best effort: the answer-cache keys of the repository (they would expire with their TTL anyway). */
    void evictCache(long repoId) {
        try {
            List<String> keys = new ArrayList<>();
            try (Cursor<String> cursor = redis.scan(
                    ScanOptions.scanOptions().match(AnswerCache.repoKeyPattern(repoId)).count(500).build())) {
                while (cursor.hasNext()) {
                    keys.add(cursor.next());
                    if (keys.size() == 500) {
                        redis.delete(keys);
                        keys.clear();
                    }
                }
            }
            if (!keys.isEmpty()) {
                redis.delete(keys);
            }
        } catch (RuntimeException e) {
            log.warn("Answer-cache cleanup after disconnect failed repoId={} ({})", repoId, e.getClass().getSimpleName());
        }
    }

    static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found.");
    }
}

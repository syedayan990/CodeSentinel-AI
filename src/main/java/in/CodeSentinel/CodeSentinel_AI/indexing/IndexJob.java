
package in.CodeSentinel.CodeSentinel_AI.indexing;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "index_jobs")
public class IndexJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "repo_id", nullable = false)
    private Long repoId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private IndexJobStatus status = IndexJobStatus.QUEUED;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private IndexPhase phase;

    @Column(name = "commit_sha", length = 40)
    private String commitSha;

    @Column(name = "total_files", nullable = false)
    private int totalFiles;

    @Column(name = "processed_files", nullable = false)
    private int processedFiles;

    @Column(name = "chunks_created", nullable = false)
    private int chunksCreated;

    @Column(name = "error_message")
    private String errorMessage;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    // ---- Part 11 (V10): incremental re-index from webhooks ----

    /** FULL = whole repository; INCREMENTAL = only files changed since {@link #baseSha}. */
    @Column(nullable = false, length = 20)
    private String mode = MODE_FULL;

    /** MANUAL = POST /api/repos/{id}/index; WEBHOOK = a GitHub push. */
    @Column(name = "trigger_source", nullable = false, length = 20)
    private String triggerSource = TRIGGER_MANUAL;

    @Column(name = "base_sha", length = 40)
    private String baseSha;

    @Column(name = "removed_files", nullable = false)
    private int removedFiles;

    // ---- V11: the max-files cap is reported, never silent ----

    /** Eligible files not indexed because {@code app.indexing.max-files} was reached. */
    @Column(name = "skipped_files", nullable = false)
    private int skippedFiles;

    @Column(name = "limit_reached", nullable = false)
    private boolean limitReached;

    public static final String MODE_FULL = "FULL";
    public static final String MODE_INCREMENTAL = "INCREMENTAL";
    public static final String TRIGGER_MANUAL = "MANUAL";
    public static final String TRIGGER_WEBHOOK = "WEBHOOK";

    protected IndexJob() {
    }

    public IndexJob(Long repoId, Long userId) {
        this.repoId = repoId;
        this.userId = userId;
    }

    /** Part 11: a webhook job that re-indexes only what changed since {@code baseSha}. */
    public static IndexJob incremental(Long repoId, Long userId, String baseSha) {
        IndexJob j = new IndexJob(repoId, userId);
        j.mode = MODE_INCREMENTAL;
        j.triggerSource = TRIGGER_WEBHOOK;
        j.baseSha = baseSha;
        return j;
    }

    public boolean isIncremental() {
        return MODE_INCREMENTAL.equals(mode);
    }

    /** Started by a webhook: the repository keeps serving its previous index, so a failure must not mark it FAILED. */
    public boolean isWebhookTriggered() {
        return TRIGGER_WEBHOOK.equals(triggerSource);
    }

    /** The diff could not be used (force push, too many files, no base): this job re-indexes everything. */
    public void switchToFull() {
        this.mode = MODE_FULL;
    }

    public void setRemovedFiles(int removedFiles) {
        this.removedFiles = Math.max(0, removedFiles);
    }

    /** V11: files skipped by the max-files cap in this run (negative counts become 0). */
    public void setSkippedFiles(int skippedFiles) {
        this.skippedFiles = Math.max(0, skippedFiles);
        this.limitReached = this.skippedFiles > 0;
    }

    public int getSkippedFiles() {
        return skippedFiles;
    }

    public boolean isLimitReached() {
        return limitReached;
    }

    public String getMode() {
        return mode;
    }

    public String getTriggerSource() {
        return triggerSource;
    }

    public String getBaseSha() {
        return baseSha;
    }

    public int getRemovedFiles() {
        return removedFiles;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public boolean isFinished() {
        return status == IndexJobStatus.DONE
                || status == IndexJobStatus.FAILED;
    }

    public void start() {
        this.status = IndexJobStatus.RUNNING;
        this.phase = IndexPhase.FETCHING;

        if (this.startedAt == null) {
            this.startedAt = Instant.now();
        }
    }

    public void requeue() {
        this.status = IndexJobStatus.QUEUED;
        this.phase = null;
        this.processedFiles = 0;
    }

    public void setPlan(int totalFiles, String commitSha) {
        this.totalFiles = totalFiles;
        this.commitSha = commitSha;
    }

    public void progress(int processedFiles) {
        this.processedFiles = processedFiles;
    }

    public void phase(IndexPhase phase) {
        this.phase = phase;
    }

    public void done(int chunksCreated) {
        this.status = IndexJobStatus.DONE;
        this.phase = null;
        this.chunksCreated = chunksCreated;
        this.finishedAt = Instant.now();
    }

    public void fail(String message) {
        this.status = IndexJobStatus.FAILED;
        this.errorMessage = message == null ? null
                : message.substring(0, Math.min(1000, message.length()));
        this.finishedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getRepoId() {
        return repoId;
    }

    public Long getUserId() {
        return userId;
    }

    public IndexJobStatus getStatus() {
        return status;
    }

    public IndexPhase getPhase() {
        return phase;
    }

    public String getCommitSha() {
        return commitSha;
    }

    public int getTotalFiles() {
        return totalFiles;
    }

    public int getProcessedFiles() {
        return processedFiles;
    }

    public int getChunksCreated() {
        return chunksCreated;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }
}

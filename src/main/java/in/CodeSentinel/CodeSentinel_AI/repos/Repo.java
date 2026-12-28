
package in.CodeSentinel.CodeSentinel_AI.repos;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "repos")
public class Repo {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "github_repo_id", nullable = false)
    private Long githubRepoId;

    @Column(name = "full_name", nullable = false, length = 200)
    private String fullName;

    @Column(name = "default_branch", nullable = false, length = 100)
    private String defaultBranch;

    @Column(name = "is_private", nullable = false)
    private boolean isPrivate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private RepoStatus status = RepoStatus.CONNECTED;

    @Column(name = "last_indexed_sha", length = 40)
    private String lastIndexedSha;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Repo() {
    }

    public Repo(
            Long userId,
            Long githubRepoId,
            String fullName,
            String defaultBranch,
            boolean isPrivate
    ) {
        this.userId = userId;
        this.githubRepoId = githubRepoId;
        this.fullName = fullName;
        this.defaultBranch = defaultBranch;
        this.isPrivate = isPrivate;
        this.status = RepoStatus.CONNECTED;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }

    // Repository indexing state management

    public void markIndexing() {
        this.status = RepoStatus.INDEXING;
    }

    public void markReady(String commitSha) {
        this.status = RepoStatus.READY;
        this.lastIndexedSha = commitSha;
    }

    public void markFailed() {
        this.status = RepoStatus.FAILED;
    }

    /** Phase K: soft disconnect (the indexed content is deleted separately, in the same transaction). */
    public void disconnect() {
        this.status = RepoStatus.DISCONNECTED;
        this.lastIndexedSha = null;
    }

    public boolean isDisconnected() {
        return status == RepoStatus.DISCONNECTED;
    }

    /** Phase K: connecting a DISCONNECTED repository again reuses its row: not indexed yet, fresh metadata. */
    public void reconnect(String fullName, String defaultBranch, boolean isPrivate) {
        updateMetadata(fullName, defaultBranch, isPrivate);
        this.status = RepoStatus.CONNECTED;
        this.lastIndexedSha = null;
    }

    public void updateMetadata(
            String fullName,
            String defaultBranch,
            boolean isPrivate
    ) {
        this.fullName = fullName;
        this.defaultBranch = defaultBranch;
        this.isPrivate = isPrivate;
    }

    // Getters

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getGithubRepoId() {
        return githubRepoId;
    }

    public String getFullName() {
        return fullName;
    }

    public String getDefaultBranch() {
        return defaultBranch;
    }

    public boolean isPrivate() {
        return isPrivate;
    }

    public RepoStatus getStatus() {
        return status;
    }

    public String getLastIndexedSha() {
        return lastIndexedSha;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}

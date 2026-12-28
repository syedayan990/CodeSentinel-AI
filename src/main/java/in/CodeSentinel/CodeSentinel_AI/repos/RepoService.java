
package in.CodeSentinel.CodeSentinel_AI.repos;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubClient;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubRepo;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

@Service
public class RepoService {

    private static final Pattern FULL_NAME_PATTERN = Pattern.compile(
            "^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$"
    );

    private final RepoRepository repoRepository;
    private final GitHubClient gitHubClient;

    public RepoService(
            RepoRepository repoRepository,
            GitHubClient gitHubClient
    ) {
        this.repoRepository = repoRepository;
        this.gitHubClient = gitHubClient;
    }

    // Connect a GitHub repository
    public Repo connect(Long userId, String fullName) {

        validateUserId(userId);

        String[] parts = parseFullName(fullName);

        String owner = parts[0];
        String name = parts[1];

        // Verify repository through GitHub API
        GitHubRepo gh = gitHubClient.getRepo(
                userId,
                owner,
                name
        );

        if (gh == null
                || gh.id() <= 0
                || gh.fullName() == null
                || gh.fullName().isBlank()
                || gh.defaultBranch() == null
                || gh.defaultBranch().isBlank()) {

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "INVALID_GITHUB_RESPONSE",
                    "GitHub returned invalid repository information."
            );
        }

        // Check whether repository is already connected. Phase K: a DISCONNECTED row of the same GitHub repository is
        // reactivated (the unique (user_id, github_repo_id) constraint allows only one row).
        java.util.Optional<Repo> existing = repoRepository.findByUserIdAndGithubRepoId(userId, gh.id());
        if (existing.isPresent()) {
            Repo old = existing.get();
            if (!old.isDisconnected()) {
                throw alreadyConnected(gh.fullName());
            }
            old.reconnect(gh.fullName(), gh.defaultBranch(), gh.isPrivate());
            return repoRepository.saveAndFlush(old);
        }

        Repo repo = new Repo(
                userId,
                gh.id(),
                gh.fullName(),
                gh.defaultBranch(),
                gh.isPrivate()
        );

        try {

            // saveAndFlush detects database constraint violations immediately
            return repoRepository.saveAndFlush(repo);

        } catch (DataIntegrityViolationException ex) {

            // Handle concurrent duplicate connection attempts
            if (repoRepository.existsByUserIdAndGithubRepoId(
                    userId,
                    gh.id()
            )) {
                throw alreadyConnected(gh.fullName());
            }

            // Do not hide unrelated database errors
            throw ex;
        }
    }

    /** Phase K: the user's connected (not disconnected) repository; 404 for unknown, foreign or disconnected. */
    public Repo requireOwned(Long userId, Long repoId) {
        validateUserId(userId);
        return repoRepository.findById(repoId)
                .filter(r -> r.getUserId().equals(userId))
                .filter(r -> !r.isDisconnected())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));
    }

    // List repositories connected by a user
    public List<Repo> listConnected(Long userId) {

        validateUserId(userId);

        // Phase K: disconnected repositories are hidden
        return repoRepository.findAllByUserIdOrderByCreatedAtDesc(
                userId
        ).stream().filter(r -> !r.isDisconnected()).toList();
    }

    // Validate and split owner/repo
    private static String[] parseFullName(String fullName) {

        if (fullName == null
                || !FULL_NAME_PATTERN.matcher(fullName).matches()) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REPO_NAME",
                    "fullName must look like owner/repo."
            );
        }

        String[] parts = fullName.split("/", -1);

        if (isDotSegment(parts[0]) || isDotSegment(parts[1])) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REPO_NAME",
                    "Invalid repository owner or name."
            );
        }

        return parts;
    }

    private static void validateUserId(Long userId) {

        if (userId == null || userId <= 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_USER_ID",
                    "A valid user ID is required."
            );
        }
    }

    private static boolean isDotSegment(String value) {
        return ".".equals(value) || "..".equals(value);
    }

    private static ApiException alreadyConnected(String fullName) {

        return new ApiException(
                HttpStatus.CONFLICT,
                "REPO_ALREADY_CONNECTED",
                "Repository " + fullName + " is already connected."
        );
    }
}

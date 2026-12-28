package in.CodeSentinel.CodeSentinel_AI.webhook;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexJob;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexingService;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;
import in.CodeSentinel.CodeSentinel_AI.webhook.WebhookDeliveryRepository.Status;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Processes verified GitHub webhook deliveries.
 * <p>
 * The controller verifies the HMAC signature before calling this service.
 * <p>
 * Pushes to the default branch of connected, already-indexed repositories
 * trigger incremental indexing for every user who connected that repository.
 * <p>
 * If a repository already has an active index job, its webhook delivery
 * is deferred and retried by DeferredWebhookSweeper.
 * <p>
 * Logs contain delivery metadata and counts only, never the webhook payload.
 */
@Service
public class GitHubWebhookService {

    private static final Logger log =
            LoggerFactory.getLogger(GitHubWebhookService.class);

    static final String ZERO_SHA =
            "0000000000000000000000000000000000000000";

    /**
     * HTTP response returned by the webhook endpoint.
     */
    public record Result(
            HttpStatus httpStatus,
            String status,
            String reason,
            int jobs,
            int deferred
    ) {

        static Result duplicate() {
            return new Result(
                    HttpStatus.OK,
                    "duplicate",
                    "delivery already processed",
                    0,
                    0
            );
        }

        static Result ignored(String reason) {
            return new Result(
                    HttpStatus.OK,
                    "ignored",
                    reason,
                    0,
                    0
            );
        }
    }

    private final WebhookDeliveryRepository deliveries;
    private final RepoRepository repos;
    private final IndexingService indexing;
    private final JsonMapper json;

    public GitHubWebhookService(
            WebhookDeliveryRepository deliveries,
            RepoRepository repos,
            IndexingService indexing,
            JsonMapper json
    ) {
        this.deliveries = deliveries;
        this.repos = repos;
        this.indexing = indexing;
        this.json = json;
    }

    /**
     * Handles a verified webhook delivery.
     * <p>
     * A delivery is claimed before any indexing work begins.
     * Previously processed or currently claimed deliveries are ignored.
     */
    public Result handle(
            String deliveryId,
            String event,
            byte[] body
    ) {

        JsonNode payload;

        // Parse the raw JSON payload.
        try {

            payload = json.readTree(body);

        } catch (RuntimeException e) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAYLOAD",
                    "The webhook payload is not valid JSON."
            );
        }

        if (payload == null || !payload.isObject()) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PAYLOAD",
                    "The webhook payload is not a JSON object."
            );
        }

        // Extract repository metadata.
        JsonNode repositoryNode = payload.path("repository");

        Long githubRepoId =
                positiveLong(repositoryNode.path("id"));

        String fullName =
                text(repositoryNode.path("full_name"));

        String ref =
                text(payload.path("ref"));

        String after =
                text(payload.path("after"));

        // Claim the delivery to prevent duplicate processing.
        if (!deliveries.claim(
                deliveryId,
                event,
                githubRepoId,
                fullName,
                ref,
                after
        )) {

            log.info(
                    "Webhook delivery {} ({}) is a duplicate; ignored",
                    deliveryId,
                    event
            );

            return Result.duplicate();
        }

        Outcome outcome;

        /*
         * Keep processing exceptions separate from the final database write.
         *
         * If finish() fails after indexing jobs have been created, we must
         * not blindly change the delivery to FAILED. Doing so could cause
         * an already-processed delivery to be retried.
         */
        try {

            outcome = switch (event) {

                case "ping" -> Outcome.ignored("ping");

                case "push" -> push(payload, githubRepoId, ref, after);

                default -> Outcome.ignored("event not handled");
            };

        } catch (RuntimeException e) {

            markFailed(deliveryId, event, e);

            throw e;
        }

        // Persist the final outcome outside the processing catch block.
        deliveries.finish(
                deliveryId,
                outcome.status(),
                outcome.reason(),
                outcome.jobIds(),
                outcome.pendingRepoIds()
        );

        log.info(
                "Webhook delivery {} ({}) -> {} ({}), jobs={}, deferred={}",
                deliveryId,
                event,
                outcome.status(),
                outcome.reason(),
                outcome.jobIds().size(),
                outcome.pendingRepoIds().size()
        );

        return outcome.toResult();
    }

    /**
     * Records a processing failure without exposing exception details.
     * <p>
     * This method is intentionally not used for failures while persisting
     * the successful final outcome.
     */
    private void markFailed(
            String deliveryId,
            String event,
            RuntimeException failure
    ) {

        String code = failure instanceof ApiException api
                ? api.getCode()
                : failure.getClass().getSimpleName();

        try {

            deliveries.finish(
                    deliveryId,
                    Status.FAILED,
                    code,
                    List.of(),
                    List.of()
            );

        } catch (RuntimeException persistenceFailure) {

            log.warn(
                    "Could not persist FAILED status for webhook delivery {} ({})",
                    deliveryId,
                    event
            );
        }

        log.warn(
                "Webhook delivery {} ({}) failed: {}",
                deliveryId,
                event,
                code
        );
    }

    /**
     * Represents the result of processing one delivery.
     */
    record Outcome(
            Status status,
            String reason,
            List<Long> jobIds,
            List<Long> pendingRepoIds
    ) {

        Outcome {
            if (status == null
                    || status == Status.RECEIVED
                    || status == Status.FAILED) {

                throw new IllegalArgumentException(
                        "Invalid successful webhook outcome"
                );
            }

            jobIds = jobIds == null
                    ? List.of()
                    : List.copyOf(jobIds);

            pendingRepoIds = pendingRepoIds == null
                    ? List.of()
                    : List.copyOf(pendingRepoIds);
        }

        static Outcome ignored(String reason) {

            return new Outcome(
                    Status.IGNORED,
                    reason,
                    List.of(),
                    List.of()
            );
        }

        Result toResult() {

            return switch (status) {

                case QUEUED -> new Result(
                        HttpStatus.ACCEPTED,
                        "queued",
                        reason,
                        jobIds.size(),
                        0
                );

                case DEFERRED -> new Result(
                        HttpStatus.ACCEPTED,
                        "deferred",
                        reason,
                        jobIds.size(),
                        pendingRepoIds.size()
                );

                case IGNORED -> Result.ignored(reason);

                case RECEIVED, FAILED -> throw new IllegalStateException(
                        "A non-final status cannot produce a successful response"
                );
            };
        }
    }

    /**
     * Processes a push event for connected repositories.
     * <p>
     * A single GitHub repository may be connected by multiple users.
     * Every eligible connection is processed independently.
     */
    Outcome push(
            JsonNode payload,
            Long githubRepoId,
            String ref,
            String after
    ) {

        // Ignore branch deletion events.
        if (payload.path("deleted").asBoolean(false)
                || (after != null && ZERO_SHA.equalsIgnoreCase(after))) {

            return Outcome.ignored("branch deleted");
        }

        // Ignore tags and non-branch references.
        if (ref == null || !ref.startsWith("refs/heads/")) {

            return Outcome.ignored("not a branch push");
        }

        if (githubRepoId == null) {

            return Outcome.ignored("no valid repository id");
        }

        // Phase K: a DISCONNECTED repository ignores pushes
        List<Repo> connected =
                repos.findAllByGithubRepoId(githubRepoId).stream().filter(r -> !r.isDisconnected()).toList();

        if (connected == null || connected.isEmpty()) {

            return Outcome.ignored("repository not connected");
        }

        List<Long> jobIds = new ArrayList<>();
        List<Long> pendingRepoIds = new ArrayList<>();

        int otherBranch = 0;
        int notIndexed = 0;

        for (Repo repo : connected) {

            try {

                // Only the connected repository's default branch is indexed.
                String defaultBranch = repo.getDefaultBranch();

                if (defaultBranch == null
                        || !ref.equals("refs/heads/" + defaultBranch)) {

                    otherBranch++;
                    continue;
                }

                // First indexing remains a manual operation.
                String lastIndexedSha = repo.getLastIndexedSha();

                if (lastIndexedSha == null || lastIndexedSha.isBlank()) {

                    notIndexed++;
                    continue;
                }

                Optional<IndexJob> job =
                        indexing.startIncremental(repo);

                if (job.isPresent()) {

                    Long jobId = job.get().getId();

                    if (jobId == null) {
                        throw new IllegalStateException(
                                "Started indexing job has no ID"
                        );
                    }

                    jobIds.add(jobId);

                } else {

                    // No job returned: leave the repository for deferred retry.
                    pendingRepoIds.add(repo.getId());
                }

            } catch (RuntimeException e) {

                /*
                 * A failure for one user/repository must not stop the
                 * processing of other connected repositories.
                 */
                Long repoId = repo.getId();

                if (repoId != null && !pendingRepoIds.contains(repoId)) {
                    pendingRepoIds.add(repoId);
                }

                log.warn(
                        "Could not queue webhook indexing for repository {}: {}",
                        repoId,
                        e.getClass().getSimpleName()
                );
            }
        }

        // At least one repository still needs a retry.
        if (!pendingRepoIds.isEmpty()) {

            return new Outcome(
                    Status.DEFERRED,
                    "one or more repository indexing jobs are pending",
                    jobIds,
                    pendingRepoIds
            );
        }

        // At least one incremental job was created.
        if (!jobIds.isEmpty()) {

            return new Outcome(
                    Status.QUEUED,
                    "incremental re-index",
                    jobIds,
                    List.of()
            );
        }

        // No eligible repository was found.
        return Outcome.ignored(
                otherBranch > 0 && notIndexed == 0
                        ? "not the default branch"
                        : "repository not indexed yet"
        );
    }

    /**
     * Extracts a positive integral GitHub repository ID.
     * Rejects decimals, overflow and non-positive values.
     */
    private static Long positiveLong(JsonNode node) {

        if (node == null
                || !node.isIntegralNumber()
                || !node.canConvertToLong()) {

            return null;
        }

        long value = node.longValue();

        return value > 0 ? value : null;
    }

    private static String text(JsonNode node) {

        return node == null || !node.isString()
                ? null
                : node.asString();
    }
}
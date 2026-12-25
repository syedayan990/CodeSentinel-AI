//package in.CodeSentinel.CodeSentinel_AI.action;
//
/// **
// * A write action proposed by an ACTION run, before it is stored as a PENDING approval.
// * Fields mirror the {@code approvals} columns from V7: {@code CREATE_ISSUE} uses {@code title} (and no
// * {@code prNumber}); {@code COMMENT_ON_PR} uses {@code prNumber} (and no {@code title}). {@code body} is the
// * exact text that would be posted after approval and must never be logged.
// */
//public record ActionDraft(String actionType, String title, Integer prNumber, String body) {
//
//    @Override
//    public String toString() {
//        // never print the title or body
//        return "ActionDraft[" + actionType + (prNumber == null ? "" : ", pr=" + prNumber) + "]";
//    }
//}

package in.CodeSentinel.CodeSentinel_AI.action;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * One proposed write action, exactly as it will be shown to the human and posted to GitHub.
 *
 * <p>The body contains the CodeSentinel footer and a hidden approval marker.
 * The outbox worker uses this marker to find an issue or comment that a
 * previous attempt may already have created, preventing duplicate posts.
 *
 * <p>The SHA-256 hash pins the exact approved payload. Before posting,
 * the worker recomputes the hash and refuses any mismatch.
 */
public record ActionDraft(
        UUID approvalId,
        ActionType type,
        String title,
        Integer prNumber,
        String body
) {

    public static final String FOOTER =
            "\n\n---\n_Drafted by CodeSentinel AI and approved by a human before posting._\n";

    private static final String HASH_SEPARATOR = "\u0000";

    public ActionDraft {

        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(body, "body");

        title = title == null ? null : title.strip();

        if (body.isBlank()) {
            throw new IllegalArgumentException("body required");
        }

        requireNoNullCharacter(title, "title");
        requireNoNullCharacter(body, "body");

        if (type == ActionType.CREATE_ISSUE) {

            if (title == null || title.isBlank() || prNumber != null) {
                throw new IllegalArgumentException(
                        "an issue needs a title and no PR number"
                );
            }

        } else if (type == ActionType.COMMENT_ON_PR) {

            if (title != null || prNumber == null || prNumber < 1) {
                throw new IllegalArgumentException(
                        "a PR comment needs a PR number and no title"
                );
            }
        }

        String expectedSuffix = FOOTER + marker(approvalId);

        if (!body.endsWith(expectedSuffix)) {
            throw new IllegalArgumentException(
                    "body must contain the expected footer and approval marker"
            );
        }

        String modelContent = body.substring(
                0,
                body.length() - expectedSuffix.length()
        );

        if (modelContent.isBlank()) {
            throw new IllegalArgumentException(
                    "model body must not be blank"
            );
        }
    }

    /**
     * Creates a draft using the model's content plus the CodeSentinel
     * footer and marker.
     */
    public static ActionDraft of(
            UUID approvalId,
            ActionType type,
            String title,
            Integer prNumber,
            String modelBody
    ) {

        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(type, "type");

        if (modelBody == null || modelBody.isBlank()) {
            throw new IllegalArgumentException(
                    "model body must not be blank"
            );
        }

        String cleanBody = modelBody.strip();

        requireNoNullCharacter(cleanBody, "modelBody");

        String cleanTitle = title == null
                ? null
                : title.strip();

        return new ActionDraft(
                approvalId,
                type,
                cleanTitle,
                prNumber,
                withFooter(cleanBody, approvalId)
        );
    }

    /**
     * Returns the SHA-256 hash of this exact approved payload.
     */
    public String sha256() {
        return sha256(type, title, prNumber, body);
    }

    /**
     * SHA-256 (hex) over the existing canonical NUL-separated payload.
     *
     * The format is intentionally unchanged for V7 compatibility.
     */
    public static String sha256(
            ActionType type,
            String title,
            Integer prNumber,
            String body
    ) {

        Objects.requireNonNull(type, "type");

        requireNoNullCharacter(title, "title");
        requireNoNullCharacter(body, "body");

        String canonical =
                type.name()
                        + HASH_SEPARATOR
                        + (title == null ? "" : title)
                        + HASH_SEPARATOR
                        + (prNumber == null ? "" : prNumber.toString())
                        + HASH_SEPARATOR
                        + (body == null ? "" : body);

        try {

            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    canonical.getBytes(StandardCharsets.UTF_8)
            );

            return HexFormat.of().formatHex(hash);

        } catch (NoSuchAlgorithmException e) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable",
                    e
            );
        }
    }

    /**
     * Generates the unique hidden marker for an approval.
     */
    public static String marker(UUID approvalId) {

        Objects.requireNonNull(approvalId, "approvalId");

        return "<!-- codesentinel-approval:" + approvalId + " -->";
    }

    /**
     * Appends the fixed footer and approval marker.
     */
    static String withFooter(String body, UUID approvalId) {

        Objects.requireNonNull(approvalId, "approvalId");

        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException(
                    "body required"
            );
        }

        String cleanBody = body.strip();

        requireNoNullCharacter(cleanBody, "body");

        return cleanBody + FOOTER + marker(approvalId);
    }

    private static void requireNoNullCharacter(String value, String field) {

        if (value != null && value.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException(
                    field + " must not contain a null character"
            );
        }
    }

    /**
     * Never prints the actual body or title.
     */
    @Override
    public String toString() {

        return "ActionDraft[approvalId=" + approvalId
                + ", type=" + type
                + ", prNumber=" + prNumber
                + ", bodyChars=" + body.length()
                + "]";
    }
}
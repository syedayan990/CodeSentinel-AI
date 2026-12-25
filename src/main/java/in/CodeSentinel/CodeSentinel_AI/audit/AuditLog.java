package in.CodeSentinel.CodeSentinel_AI.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Writes to the append-only audit_log table (V7).
 *
 * <p>Joins the caller's transaction, so an audit row commits or rolls
 * back together with the change it describes.
 *
 * <p>Details contain non-secret metadata only: IDs, enums, numbers,
 * booleans, hashes, codes and short strings.
 *
 * <p>Issue bodies, tokens, prompts, model output and raw exception
 * messages must never be passed to this class.
 */
@Repository
public class AuditLog {

    public enum ActorType {
        USER,
        AGENT,
        SYSTEM
    }

    static final int MAX_STRING = 500;

    private static final int MAX_KEY_LENGTH = 100;

    /*
     * V7 constraint:
     * octet_length(details::text) <= 4000.
     *
     * Use a lower application-side limit to leave room for JSONB's
     * textual representation.
     */
    private static final int MAX_DETAILS_JSON_BYTES = 3_500;

    private static final String INSERT = """
            INSERT INTO audit_log (
                actor_type,
                actor_user_id,
                action,
                target_type,
                target_id,
                details
            )
            VALUES (?, ?, ?, ?, ?, ?::jsonb)
            """;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public AuditLog(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ----------------------------------------------------------
    // Record audit event
    // ----------------------------------------------------------

    /**
     * Inserts one audit event.
     * <p>
     * JdbcTemplate participates in the active Spring transaction.
     */
    public void record(
            ActorType actorType,
            Long actorUserId,
            String action,
            String targetType,
            String targetId,
            Map<String, Object> details) {

        if (actorType == null) {
            throw new IllegalArgumentException(
                    "actor type is required"
            );
        }

        action = validateText(
                "action",
                action,
                40
        );

        targetType = validateText(
                "target type",
                targetType,
                30
        );

        targetId = validateText(
                "target id",
                targetId,
                100
        );

        if (actorUserId != null && actorUserId <= 0) {
            throw new IllegalArgumentException(
                    "actor user id must be positive"
            );
        }

        if (actorType == ActorType.USER && actorUserId == null) {
            throw new IllegalArgumentException(
                    "a USER audit entry needs the user id"
            );
        }

        Map<String, Object> safeDetails = check(details);

        String detailsJson = json.writeValueAsString(safeDetails);

        int jsonBytes = detailsJson.getBytes(StandardCharsets.UTF_8).length;

        if (jsonBytes > MAX_DETAILS_JSON_BYTES) {
            throw new IllegalArgumentException(
                    "audit details exceed the allowed size"
            );
        }

        jdbc.update(
                INSERT,
                actorType.name(),
                actorUserId,
                action,
                targetType,
                targetId,
                detailsJson
        );
    }

    // ----------------------------------------------------------
    // Details helper
    // ----------------------------------------------------------

    /**
     * Builds metadata from key/value pairs.
     * <p>
     * Example:
     * <p>
     * details(
     * "runId", runId,
     * "actionType", actionType,
     * "attempts", 2
     * )
     * <p>
     * Null values are skipped.
     */
    public static Map<String, Object> details(Object... keyValues) {

        if (keyValues == null || keyValues.length % 2 != 0) {
            throw new IllegalArgumentException(
                    "details need key/value pairs"
            );
        }

        Map<String, Object> result = new LinkedHashMap<>();

        for (int i = 0; i < keyValues.length; i += 2) {

            Object rawKey = keyValues[i];
            Object value = keyValues[i + 1];

            if (!(rawKey instanceof String key)) {
                throw new IllegalArgumentException(
                        "audit detail keys must be strings"
                );
            }

            validateKey(key);

            if (value == null) {
                continue;
            }

            Object safeValue;

            if (value instanceof Enum<?> || value instanceof UUID) {
                safeValue = value.toString();
            } else {
                safeValue = value;
            }

            if (result.putIfAbsent(key, safeValue) != null) {
                throw new IllegalArgumentException(
                        "duplicate audit detail key: " + key
                );
            }
        }

        return check(result);
    }

    // ----------------------------------------------------------
    // Detail validation
    // ----------------------------------------------------------

    /**
     * Copies and validates the details map.
     * <p>
     * Allowed values:
     * - String (maximum 500 characters)
     * - Boolean
     * - Safe finite numeric types
     * <p>
     * Nested objects, arrays and arbitrary Java objects are rejected.
     */
    static Map<String, Object> check(Map<String, Object> details) {

        Map<String, Object> copy = new LinkedHashMap<>();

        if (details == null || details.isEmpty()) {
            return copy;
        }

        for (Map.Entry<String, Object> entry : details.entrySet()) {

            String key = entry.getKey();

            validateKey(key);

            Object value = entry.getValue();

            // Null values are omitted from audit metadata.
            if (value == null) {
                continue;
            }

            boolean allowed = value instanceof Boolean
                    || isSafeNumber(value)
                    || value instanceof String s
                    && s.length() <= MAX_STRING
                    && s.indexOf('\u0000') < 0;

            if (!allowed) {
                throw new IllegalArgumentException(
                        "audit detail not allowed for key: " + key
                );
            }

            copy.put(key, value);
        }

        return copy;
    }

    // ----------------------------------------------------------
    // Helpers
    // ----------------------------------------------------------

    private static String validateText(
            String field,
            String value,
            int maxLength) {

        if (value == null) {
            throw new IllegalArgumentException(
                    field + " is required"
            );
        }

        String clean = value.strip();

        if (clean.isEmpty()
                || clean.length() > maxLength
                || clean.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "invalid " + field
            );
        }

        return clean;
    }

    private static void validateKey(String key) {

        if (key == null
                || key.isBlank()
                || key.length() > MAX_KEY_LENGTH
                || key.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "invalid audit detail key"
            );
        }
    }

    private static boolean isSafeNumber(Object value) {

        if (value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof BigInteger
                || value instanceof BigDecimal) {

            return true;
        }

        if (value instanceof Float number) {
            return Float.isFinite(number);
        }

        if (value instanceof Double number) {
            return Double.isFinite(number);
        }

        return false;
    }
}
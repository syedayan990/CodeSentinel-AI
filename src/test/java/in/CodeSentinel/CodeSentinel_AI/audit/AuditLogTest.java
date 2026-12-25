package in.CodeSentinel.CodeSentinel_AI.audit;

import in.CodeSentinel.CodeSentinel_AI.action.ActionType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

/** Part 8 Step 10: audit details are small, scalar, non-secret metadata (offline, no database). */
class AuditLogTest {

    @Test
    void detailsSkipNullsAndStringifyIdsAndEnums() {
        UUID run = UUID.fromString("00000000-0000-0000-0000-000000000042");

        Map<String, Object> d = AuditLog.details(
                "runId", run,
                "actionType", ActionType.CREATE_ISSUE,
                "attempts", 2,
                "retryable", true,
                "errorCode", null,
                "sha256", "ab".repeat(32));

        assertThat(d).containsExactly(
                entry("runId", "00000000-0000-0000-0000-000000000042"),
                entry("actionType", "CREATE_ISSUE"),
                entry("attempts", 2),
                entry("retryable", true),
                entry("sha256", "ab".repeat(32)));
        assertThat(d).doesNotContainKey("errorCode");
        assertThat(AuditLog.details()).isEmpty();
        assertThat(AuditLog.check(null)).isEmpty();
    }

    @Test
    void onlySmallScalarDetailsAreAccepted() {
        // accepted scalars, including the 500-character string limit
        assertThat(AuditLog.details("s", "x".repeat(AuditLog.MAX_STRING), "l", 5L, "d", 1.5, "b", BigDecimal.ONE))
                .hasSize(4);

        // not scalar
        for (Object bad : new Object[]{List.of("a"), Map.of("k", "v"), new Object(), new int[]{1}, 'c'}) {
            assertThatThrownBy(() -> AuditLog.details("k", bad)).as(bad.getClass().getSimpleName())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // too long, NUL, non-finite
        assertThatThrownBy(() -> AuditLog.details("k", "x".repeat(AuditLog.MAX_STRING + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k", "a\u0000b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k", Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k", Float.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
        // malformed key/value pairs
        assertThatThrownBy(() -> AuditLog.details("k")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details((Object[]) null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details(1, "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details(" ", "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k\u0000", "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k".repeat(101), "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditLog.details("k", 1, "k", 2)).isInstanceOf(IllegalArgumentException.class);

        // the same rules apply to a map passed straight to check()
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("ok", 1);
        nested.put("nested", Map.of("a", 1));
        assertThatThrownBy(() -> AuditLog.check(nested)).isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> withNull = new LinkedHashMap<>();
        withNull.put("ok", 1);
        withNull.put("skip", null);
        assertThat(AuditLog.check(withNull)).containsExactly(entry("ok", 1));
    }
}

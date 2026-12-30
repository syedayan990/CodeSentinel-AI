package io.github.syedayan990.codesentinel.action;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Step 11 preflight B1: outbox lease tokens (offline; SQL shape and argument fencing). */
class OutboxRepositoryTest {

    private static final String TOKEN = "0b7e7d2c-3f4a-4b5c-8d9e-0f1a2b3c4d5e";
    private static final String URL = "https://github.com/o/r/issues/7";

    private JdbcTemplate jdbc;
    private OutboxRepository repo;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        repo = new OutboxRepository(jdbc);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void claimGeneratesAFreshTokenPerRowInTheDatabaseAndReturnsTheStoredValue() throws Exception {
        repo.claimDue(Duration.ofMinutes(2), 3);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RowMapper> mapper = ArgumentCaptor.forClass(RowMapper.class);
        // only the lease seconds and the limit are bound: no caller-supplied worker id is ever stored
        verify(jdbc).query(sql.capture(), mapper.capture(), eq(120.0), eq(3));
        String claim = sql.getValue().replaceAll("\\s+", " ");
        assertThat(claim).contains("worker_id = gen_random_uuid()::text", "attempts = o.attempts + 1",
                "FOR UPDATE SKIP LOCKED", "RETURNING o.id, o.approval_id, o.attempts, o.max_attempts, o.created_at, o.worker_id");
        assertThat(claim).doesNotContain("worker_id = ?");

        // the returned token is exactly the stored worker_id
        ResultSet rs = mock(ResultSet.class);
        UUID approval = UUID.randomUUID();
        when(rs.getLong("id")).thenReturn(5L);
        when(rs.getObject("approval_id", UUID.class)).thenReturn(approval);
        when(rs.getInt("attempts")).thenReturn(1);
        when(rs.getInt("max_attempts")).thenReturn(5);
        when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.EPOCH));
        when(rs.getString("worker_id")).thenReturn(TOKEN);
        OutboxRepository.Claimed c = (OutboxRepository.Claimed) mapper.getValue().mapRow(rs, 0);
        assertThat(c).isEqualTo(new OutboxRepository.Claimed(5L, approval, 1, 5, Instant.EPOCH, TOKEN));
        assertThat(c.leaseToken()).isEqualTo(TOKEN);
        // a stored value that is not a lease token is refused rather than trusted
        when(rs.getString("worker_id")).thenReturn("outbox:host:1:abcd1234");
        assertThatThrownBy(() -> mapper.getValue().mapRow(rs, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyFencedUpdateUsesTheExactTokenAndAnUnexpiredLease() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        assertThat(repo.markDone(5L, TOKEN, "7", URL)).isTrue();
        assertThat(repo.markRetry(5L, TOKEN, ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofSeconds(10))).isTrue();
        assertThat(repo.markFailed(5L, TOKEN, ActionErrorCode.GITHUB_NOT_FOUND)).isTrue();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq("7"), eq(URL), eq(5L), eq(TOKEN));
        verify(jdbc).update(sql.capture(), eq("GITHUB_UNAVAILABLE"), eq(10.0), eq(5L), eq(TOKEN));
        verify(jdbc).update(sql.capture(), eq("GITHUB_NOT_FOUND"), eq(5L), eq(TOKEN));
        for (String s : sql.getAllValues()) {
            assertThat(s.replaceAll("\\s+", " ")).contains(
                    "WHERE id = ? AND worker_id = ? AND status = 'IN_PROGRESS' AND lease_expires_at > clock_timestamp()",
                    "worker_id = NULL", "lease_expires_at = NULL");
        }

        // zero rows updated = the lease was lost (expired or reclaimed under a new token)
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThat(repo.markDone(5L, TOKEN, "7", URL)).isFalse();
        assertThat(repo.markRetry(5L, TOKEN, ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofSeconds(1))).isFalse();
        assertThat(repo.markFailed(5L, TOKEN, ActionErrorCode.INTERNAL_ERROR)).isFalse();
    }

    @Test
    void anythingButACanonicalLowerCaseUuidIsRefusedAsALeaseToken() {
        String[] bad = {null, "", "outbox:host:1234:abcd1234", TOKEN.toUpperCase(), "{" + TOKEN + "}",
                TOKEN.replace("-", ""), TOKEN + " ", TOKEN.substring(1)};
        for (String token : bad) {
            assertThatThrownBy(() -> repo.markDone(5L, token, "7", URL)).as(String.valueOf(token))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> repo.markRetry(5L, token, ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofSeconds(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> repo.markFailed(5L, token, ActionErrorCode.INTERNAL_ERROR))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OutboxRepository.Claimed(5L, UUID.randomUUID(), 1, 5, Instant.EPOCH, token))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verify(jdbc, never()).update(anyString(), any(Object[].class));

        // the token is a credential-like fence: it is never printed
        assertThat(new OutboxRepository.Claimed(5L, UUID.randomUUID(), 1, 5, Instant.EPOCH, TOKEN).toString())
                .doesNotContain(TOKEN);
    }
}

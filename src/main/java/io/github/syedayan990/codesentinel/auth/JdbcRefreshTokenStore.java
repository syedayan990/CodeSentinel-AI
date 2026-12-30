package io.github.syedayan990.codesentinel.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@link RefreshTokenStore} on V13 {@code refresh_tokens}. Hashes only; no token, IP or user agent. */
@Repository
public class JdbcRefreshTokenStore implements RefreshTokenStore {

    static final String INSERT = """
            INSERT INTO refresh_tokens (user_id, family_id, token_hash, expires_at, family_expires_at)
            VALUES (?, ?, ?, ?, ?)
            RETURNING id""";

    static final String FIND_FOR_UPDATE = """
            SELECT id, user_id, family_id, expires_at, family_expires_at, revoked_at, replaced_by_id
            FROM refresh_tokens WHERE token_hash = ? FOR UPDATE""";

    static final String MARK_REPLACED = """
            UPDATE refresh_tokens SET revoked_at = ?, last_used_at = ?, replaced_by_id = ?
            WHERE id = ? AND revoked_at IS NULL""";

    static final String TOUCH = "UPDATE refresh_tokens SET last_used_at = ? WHERE id = ?";

    static final String REVOKE_FAMILY = """
            UPDATE refresh_tokens SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL""";

    static final String REVOKE_USER = """
            UPDATE refresh_tokens SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL
            RETURNING family_id""";

    private final JdbcTemplate jdbc;

    public JdbcRefreshTokenStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public long insert(long userId, UUID familyId, String tokenHash, Instant expiresAt, Instant familyExpiresAt) {
        Long id = jdbc.queryForObject(INSERT, Long.class, userId, familyId, tokenHash, Timestamp.from(expiresAt),
                Timestamp.from(familyExpiresAt));
        if (id == null) {
            throw new IllegalStateException("refresh token insert returned no id");
        }
        return id;
    }

    @Override
    public Optional<Row> findForUpdate(String tokenHash) {
        List<Row> rows = jdbc.query(FIND_FOR_UPDATE, (rs, i) -> new Row(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getObject("family_id", UUID.class),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("family_expires_at").toInstant(),
                rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                (Long) rs.getObject("replaced_by_id", Long.class)), tokenHash);
        return rows.stream().findFirst();
    }

    @Override
    public boolean markReplaced(long oldId, long newId, Instant now) {
        Timestamp t = Timestamp.from(now);
        return jdbc.update(MARK_REPLACED, t, t, newId, oldId) == 1;
    }

    @Override
    public void touch(long id, Instant now) {
        jdbc.update(TOUCH, Timestamp.from(now), id);
    }

    @Override
    public boolean familyActive(UUID familyId) {
        Boolean active = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM refresh_tokens WHERE family_id = ? AND revoked_at IS NULL)",
                Boolean.class, familyId);
        return Boolean.TRUE.equals(active);
    }

    @Override
    public int revokeFamily(UUID familyId, Instant now) {
        return jdbc.update(REVOKE_FAMILY, Timestamp.from(now), familyId);
    }

    @Override
    public List<UUID> revokeAllOfUser(long userId, Instant now) {
        return jdbc.query(REVOKE_USER, (rs, i) -> rs.getObject(1, UUID.class), Timestamp.from(now), userId)
                .stream().distinct().toList();
    }
}

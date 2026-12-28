package in.CodeSentinel.CodeSentinel_AI.auth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase K: persistence of refresh tokens (V13 {@code refresh_tokens}). Only SHA-256 hashes are stored or looked up.
 * {@link JdbcRefreshTokenStore} is the production store; tests use an in-memory one.
 */
public interface RefreshTokenStore {

    /** One stored token (never the token itself). */
    record Row(long id, long userId, UUID familyId, Instant expiresAt, Instant familyExpiresAt, Instant revokedAt,
               Long replacedById) {
    }

    /** Stores a new token and returns its id. */
    long insert(long userId, UUID familyId, String tokenHash, Instant expiresAt, Instant familyExpiresAt);

    /** The row with this hash, locked for the caller's transaction ({@code FOR UPDATE}). */
    Optional<Row> findForUpdate(String tokenHash);

    /** Marks {@code oldId} used, revoked and replaced by {@code newId}; false if it was already revoked. */
    boolean markReplaced(long oldId, long newId, Instant now);

    /** Records a grace-window use of an already-replaced token (no rotation). */
    void touch(long id, Instant now);

    /** True while the family still has a token that is not revoked (not logged out, not stolen). */
    boolean familyActive(UUID familyId);

    /** Revokes every not yet revoked token of the family; returns how many. */
    int revokeFamily(UUID familyId, Instant now);

    /** Revokes every family of the user; returns the families that had a live token. */
    List<UUID> revokeAllOfUser(long userId, Instant now);
}

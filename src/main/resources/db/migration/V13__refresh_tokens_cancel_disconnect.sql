-- ==========================================
-- V13 (Phase K): refresh tokens, cancellable review runs, disconnected repositories
-- ==========================================
--
-- refresh_tokens : opaque refresh tokens of the sign-in session (POST /api/auth/refresh). Only the SHA-256 hash of a
--                  token is stored, never the token. One "family" per sign-in; rotation revokes the old row and
--                  points it at its replacement (replaced_by_id). family_expires_at caps the whole session.
--                  No IP addresses or user agents are stored.
-- agent_runs     : chk_agent_runs_action_states (V7) also forbade CANCELLED for REVIEW runs; a user can now cancel a
--                  review run (POST /api/agent-runs/{id}/cancel). WAITING_APPROVAL / EXECUTING stay ACTION-only.
-- repos          : DISCONNECTED (DELETE /api/repos/{id} is a soft disconnect: indexed content is deleted, agent
--                  history, approvals, outbox and the audit log are kept, as V5 / V7 require).
--
-- V1-V12 and the V7 triggers are unchanged.

CREATE TABLE refresh_tokens
(
    id                BIGSERIAL PRIMARY KEY,
    user_id           BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    family_id         UUID        NOT NULL,
    token_hash        CHAR(64)    NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at        TIMESTAMPTZ NOT NULL,
    family_expires_at TIMESTAMPTZ NOT NULL,
    last_used_at      TIMESTAMPTZ,
    revoked_at        TIMESTAMPTZ,
    replaced_by_id    BIGINT REFERENCES refresh_tokens (id),

    CONSTRAINT uq_refresh_tokens_hash UNIQUE (token_hash),
    CONSTRAINT chk_refresh_tokens_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_refresh_tokens_expiry CHECK (expires_at > created_at AND family_expires_at >= expires_at)
);

CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family_id);
CREATE INDEX idx_refresh_tokens_user_active ON refresh_tokens (user_id) WHERE revoked_at IS NULL;

ALTER TABLE agent_runs DROP CONSTRAINT chk_agent_runs_action_states;
ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_action_states
        CHECK (run_kind = 'ACTION' OR status NOT IN ('WAITING_APPROVAL', 'EXECUTING'));

ALTER TABLE repos DROP CONSTRAINT chk_repos_status;
ALTER TABLE repos
    ADD CONSTRAINT chk_repos_status CHECK (status IN ('CONNECTED', 'INDEXING', 'READY', 'FAILED', 'DISCONNECTED'));

COMMENT ON TABLE refresh_tokens IS
    'Phase K: refresh-token rotation. Only SHA-256 hashes are stored; never tokens, IP addresses or user agents.';

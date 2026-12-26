-- ==========================================
-- V10: GitHub webhooks + incremental re-index (Part 11)
-- ==========================================
--
-- webhook_deliveries : one row per X-GitHub-Delivery id, inserted only AFTER the HMAC signature was verified
--                      (the application enforces that; the schema cannot). The primary key makes a redelivery
--                      of the same id a no-op (except after FAILED).
--                      The payload itself is NOT stored: only routing facts (event, repo, ref, head sha).
-- index_jobs         : mode (FULL / INCREMENTAL), what started the job (MANUAL / WEBHOOK), the commit the
--                      incremental diff started from, and how many indexed files it removed.
--
-- Additive only: V1-V9 are unchanged; existing jobs become FULL / MANUAL (constant defaults on ADD COLUMN).
--
-- Schema facts this migration relies on (V2, V3):
--   repos.id and index_jobs.id are BIGSERIAL (bigint), so job_ids / pending_repo_ids are BIGINT[].
--   Array elements cannot carry foreign keys: a listed job or repository may be deleted later, and readers
--   must treat a missing id as gone.
--   repos.github_repo_id is BIGINT NOT NULL; its only index is the composite uq_repos_user_github_repo
--   (user_id, github_repo_id), whose leading column is user_id, so it cannot serve a lookup by
--   github_repo_id alone. idx_repos_github_repo_id is therefore not redundant, and it is NOT unique:
--   several users may connect the same GitHub repository.
--   No foreign key from webhook_deliveries to repos: github_repo_id is GitHub's id, shared by every
--   user who connected the repository, and a delivery may name a repository nobody connected.

CREATE TABLE webhook_deliveries
(
    delivery_id      VARCHAR(100) PRIMARY KEY,
    event            VARCHAR(50)  NOT NULL,
    github_repo_id   BIGINT,
    repo_full_name   VARCHAR(200),
    ref              VARCHAR(255),
    after_sha        VARCHAR(40),
    status           VARCHAR(20)  NOT NULL,
    result           VARCHAR(100),
    job_ids          BIGINT[]     NOT NULL DEFAULT '{}',
    pending_repo_ids BIGINT[]     NOT NULL DEFAULT '{}',
    attempts         INT          NOT NULL DEFAULT 1,
    received_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    processed_at     TIMESTAMPTZ,

    CONSTRAINT chk_webhook_deliveries_status
        CHECK (status IN ('RECEIVED', 'QUEUED', 'DEFERRED', 'IGNORED', 'FAILED')),
    CONSTRAINT chk_webhook_deliveries_id
        CHECK (char_length(delivery_id) BETWEEN 1 AND 100),
    CONSTRAINT chk_webhook_deliveries_attempts
        CHECK (attempts >= 1)
);

-- the sweeper retries deferred deliveries oldest first
CREATE INDEX idx_webhook_deliveries_deferred
    ON webhook_deliveries (received_at) WHERE status = 'DEFERRED';

-- retention: old deliveries are purged by received_at
CREATE INDEX idx_webhook_deliveries_received
    ON webhook_deliveries (received_at);

-- a push names the GitHub repository id; every user who connected that repository has a row
CREATE INDEX idx_repos_github_repo_id
    ON repos (github_repo_id);

ALTER TABLE index_jobs
    ADD COLUMN mode           VARCHAR(20) NOT NULL DEFAULT 'FULL',
    ADD COLUMN trigger_source VARCHAR(20) NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN base_sha       VARCHAR(40),
    ADD COLUMN removed_files  INT         NOT NULL DEFAULT 0;

ALTER TABLE index_jobs
    ADD CONSTRAINT chk_index_jobs_mode CHECK (mode IN ('FULL', 'INCREMENTAL')),
    ADD CONSTRAINT chk_index_jobs_trigger_source CHECK (trigger_source IN ('MANUAL', 'WEBHOOK')),
    ADD CONSTRAINT chk_index_jobs_removed_files CHECK (removed_files >= 0);

COMMENT ON TABLE webhook_deliveries IS
    'Part 11: verified GitHub webhook deliveries, deduplicated by X-GitHub-Delivery. No payloads stored.';
COMMENT ON COLUMN webhook_deliveries.delivery_id IS
    'X-GitHub-Delivery header. Inserted only after the HMAC signature was verified (application-enforced).';
COMMENT ON COLUMN webhook_deliveries.github_repo_id IS
    'GitHub repository id from the payload (matches repos.github_repo_id of every user who connected it).';
COMMENT ON COLUMN webhook_deliveries.after_sha IS
    'Head commit after the push (payload "after").';
COMMENT ON COLUMN webhook_deliveries.job_ids IS
    'index_jobs.id values started for this delivery. Not foreign keys: a listed job may have been deleted.';
COMMENT ON COLUMN webhook_deliveries.pending_repo_ids IS
    'repos.id values still waiting (DEFERRED: a job was already active). Not foreign keys.';
COMMENT ON COLUMN webhook_deliveries.attempts IS
    'Times this delivery id was claimed: 1, plus 1 for each redelivery re-claimed after FAILED.';
COMMENT ON COLUMN index_jobs.mode IS
    'FULL = whole repository re-indexed; INCREMENTAL = only files changed since base_sha.';
COMMENT ON COLUMN index_jobs.trigger_source IS
    'MANUAL = started by the user; WEBHOOK = started by a verified GitHub push.';
COMMENT ON COLUMN index_jobs.base_sha IS
    'Commit the incremental diff started from. May stay set when an incremental job falls back to FULL.';
COMMENT ON COLUMN index_jobs.removed_files IS
    'Files an incremental job dropped from the index without re-indexing them (deleted, renamed away or now '
    'skipped); 0 unless set by an incremental job.';

-- 1. agent_runs: new states, run kind and the review run an action run is based on
ALTER TABLE agent_runs
DROP
CONSTRAINT chk_agent_runs_status;

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_status
        CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'INCOMPLETE', 'STEP_LIMIT_REACHED',
                          'BUDGET_EXCEEDED', 'FAILED', 'WAITING_APPROVAL', 'EXECUTING', 'CANCELLED'));

-- Kept from the original V7 design. No V1-V6 object depends on it (agent_steps references agent_runs(id) only).
ALTER TABLE agent_runs
    ADD CONSTRAINT uq_agent_runs_id_user UNIQUE (id, user_id);

-- Existing rows and Part 7 inserts (which do not name this column) become REVIEW runs.
ALTER TABLE agent_runs
    ADD COLUMN run_kind VARCHAR(20) NOT NULL DEFAULT 'REVIEW';

ALTER TABLE agent_runs
    ADD COLUMN source_run_id UUID;

-- Always 'REVIEW' when a source is set: lets fk_agent_runs_source_owner require that the source is a REVIEW run.
ALTER TABLE agent_runs
    ADD COLUMN source_run_kind VARCHAR(20)
        GENERATED ALWAYS AS (CASE WHEN source_run_id IS NULL THEN NULL ELSE 'REVIEW' END) STORED;

-- Always 'COMPLETED' when a source is set: lets fk_agent_runs_source_owner require (at insert, and for as long
-- as the reference exists) that the source review is COMPLETED.
ALTER TABLE agent_runs
    ADD COLUMN source_run_status VARCHAR(30)
        GENERATED ALWAYS AS (CASE WHEN source_run_id IS NULL THEN NULL ELSE 'COMPLETED' END) STORED;

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_run_kind
        CHECK (run_kind IN ('REVIEW', 'ACTION'));

-- REVIEW runs never have a source; ACTION runs always do (both sides are non-NULL booleans).
ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_source_by_kind
        CHECK ((run_kind = 'ACTION') = (source_run_id IS NOT NULL));

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_source_not_self
        CHECK (source_run_id IS NULL OR source_run_id <> id);

-- Approval states belong to ACTION runs only.
ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_action_states
        CHECK (run_kind = 'ACTION' OR status NOT IN ('WAITING_APPROVAL', 'EXECUTING', 'CANCELLED'));

-- Target for approvals: same user, same repository, ACTION kind (id is the primary key, so this cannot reject
-- existing rows).
ALTER TABLE agent_runs
    ADD CONSTRAINT uq_agent_runs_id_owner_kind UNIQUE (id, user_id, repo_id, run_kind);

-- Target for the source reference, including status (id is the primary key, so this cannot reject existing rows).
ALTER TABLE agent_runs
    ADD CONSTRAINT uq_agent_runs_id_owner_kind_status UNIQUE (id, user_id, repo_id, run_kind, status);

-- The source must be a COMPLETED REVIEW run of the same user and repository, and while it is referenced its
-- status cannot change (ON UPDATE RESTRICT on a referenced key column). PostgreSQL's foreign-key locking makes
-- this hold under concurrency: an insert and a status change of the same source serialize, and the second one
-- is re-checked against the committed row.
ALTER TABLE agent_runs
    ADD CONSTRAINT fk_agent_runs_source_owner
        FOREIGN KEY (source_run_id, user_id, repo_id, source_run_kind, source_run_status)
            REFERENCES agent_runs (id, user_id, repo_id, run_kind, status)
            ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX idx_agent_runs_source
    ON agent_runs (source_run_id) WHERE source_run_id IS NOT NULL;

-- run_kind and source_run_id are immutable (the generated source_run_kind / source_run_status follow them).
CREATE FUNCTION codesentinel_agent_runs_kind_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
BEGIN
    IF
NEW.run_kind IS DISTINCT FROM OLD.run_kind
        OR NEW.source_run_id IS DISTINCT FROM OLD.source_run_id THEN
        RAISE EXCEPTION 'run_kind and source_run_id are immutable' USING ERRCODE = '23514';
END IF;
RETURN NEW;
END;
$function$;

CREATE TRIGGER trg_agent_runs_kind_guard
    BEFORE UPDATE OF run_kind, source_run_id
    ON agent_runs
    FOR EACH ROW EXECUTE FUNCTION codesentinel_agent_runs_kind_guard();

COMMENT
ON COLUMN agent_runs.run_kind IS
    'REVIEW (Part 7 review run) or ACTION (drafts one approval-gated GitHub write). Immutable.';
COMMENT
ON COLUMN agent_runs.source_run_id IS
    'Set only for ACTION runs: the COMPLETED review run (same user and repository) whose validated findings '
    'the proposed write action is based on. Immutable; the source cannot leave COMPLETED while referenced '
    '(fk_agent_runs_source_owner, ON UPDATE RESTRICT).';
COMMENT
ON COLUMN agent_runs.source_run_kind IS
    'Generated: REVIEW when source_run_id is set. Part of fk_agent_runs_source_owner. Not writable.';
COMMENT
ON COLUMN agent_runs.source_run_status IS
    'Generated: COMPLETED when source_run_id is set. Part of fk_agent_runs_source_owner. Not writable.';

-- Shared guard: TRUNCATE skips row triggers, so protected tables also get a statement-level trigger.
CREATE FUNCTION codesentinel_block_truncate() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
BEGIN
    RAISE
EXCEPTION '% cannot be truncated', TG_TABLE_NAME USING ERRCODE = '42501';
END;
$function$;

-- 2. Approvals
CREATE TABLE approvals
(
    id             UUID PRIMARY KEY,
    run_id         UUID        NOT NULL,
    user_id        BIGINT      NOT NULL,
    repo_id        BIGINT      NOT NULL,
    run_kind       VARCHAR(20) GENERATED ALWAYS AS ('ACTION') STORED,
    action_type    VARCHAR(30) NOT NULL,
    title          VARCHAR(256),
    pr_number      INT,
    body           TEXT        NOT NULL,
    payload_sha256 CHAR(64)    NOT NULL,
    status         VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    decided_by     BIGINT,
    decided_at     TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at     TIMESTAMPTZ NOT NULL,

    -- exactly one approval per action run
    CONSTRAINT uq_approvals_run UNIQUE (run_id),

    -- target for the outbox's (approval_id, payload_sha256) foreign key
    CONSTRAINT uq_approvals_id_sha256 UNIQUE (id, payload_sha256),

    -- the run must be an ACTION run of this user and repository
    CONSTRAINT fk_approvals_run_owner
        FOREIGN KEY (run_id, user_id, repo_id, run_kind) REFERENCES agent_runs (id, user_id, repo_id, run_kind)
            ON DELETE RESTRICT ON UPDATE RESTRICT,

    -- reuses V5's uq_repos_id_user
    CONSTRAINT fk_approvals_repo_owner
        FOREIGN KEY (repo_id, user_id) REFERENCES repos (id, user_id)
            ON DELETE RESTRICT ON UPDATE RESTRICT,

    CONSTRAINT fk_approvals_decided_by
        FOREIGN KEY (decided_by) REFERENCES users (id)
            ON DELETE RESTRICT,

    CONSTRAINT chk_approvals_action_type
        CHECK (action_type IN ('CREATE_ISSUE', 'COMMENT_ON_PR')),

    CONSTRAINT chk_approvals_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),

    -- NULL-safe: each branch tests IS [NOT] NULL before comparing, so no branch can evaluate to NULL
    CONSTRAINT chk_approvals_payload_shape
        CHECK ((action_type = 'CREATE_ISSUE'
            AND pr_number IS NULL
            AND title IS NOT NULL
            AND length(btrim(title, E' \t\r\n')) BETWEEN 1 AND 256)
            OR (action_type = 'COMMENT_ON_PR'
                AND title IS NULL
                AND pr_number IS NOT NULL
                AND pr_number > 0)),

    CONSTRAINT chk_approvals_body
        CHECK (length(body) BETWEEN 1 AND 10000 AND length(btrim(body, E' \t\r\n')) > 0),

    CONSTRAINT chk_approvals_sha256
        CHECK (payload_sha256 ~ '^[0-9a-f]{64}$'
) ,

    CONSTRAINT chk_approvals_decision
        CHECK ((status = 'PENDING' AND decided_at IS NULL AND decided_by IS NULL)
            OR (status IN ('APPROVED', 'REJECTED') AND decided_at IS NOT NULL AND decided_by IS NOT NULL)
            OR (status = 'EXPIRED' AND decided_at IS NOT NULL AND decided_by IS NULL)),

    -- only the owner decides (the project has no admin-approval requirement)
    CONSTRAINT chk_approvals_decided_by_owner
        CHECK (decided_by IS NULL OR decided_by = user_id),

    CONSTRAINT chk_approvals_expiry
        CHECK (expires_at > created_at)
);

CREATE INDEX idx_approvals_user_created
    ON approvals (user_id, created_at DESC);

CREATE INDEX idx_approvals_pending_expiry
    ON approvals (expires_at) WHERE status = 'PENDING';

-- Insert: a proposal starts PENDING, undecided and unexpired, and only from the ACTION run drafting it.
-- Update: payload immutable; only PENDING -> APPROVED | REJECTED before expiry, or -> EXPIRED after it.
-- Delete: never.
CREATE FUNCTION codesentinel_approvals_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
DECLARE
ts         TIMESTAMPTZ := clock_timestamp();
    run_status
VARCHAR(30);
BEGIN
    IF
TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'approvals cannot be deleted' USING ERRCODE = '42501';
END IF;

    IF
TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.decided_by IS NOT NULL OR NEW.decided_at IS NOT NULL THEN
            RAISE EXCEPTION 'a new approval must be PENDING and undecided' USING ERRCODE = '23514';
END IF;
        IF
NEW.expires_at <= ts THEN
            RAISE EXCEPTION 'a new approval must not already be expired' USING ERRCODE = '23514';
END IF;
        -- a foreign, cross-repository or REVIEW run finds no row here and is rejected by
        -- fk_approvals_run_owner (23503)
SELECT r.status
INTO run_status
FROM agent_runs r
WHERE r.id = NEW.run_id
  AND r.user_id = NEW.user_id
  AND r.repo_id = NEW.repo_id
  AND r.run_kind = 'ACTION'
    FOR SHARE;
IF
FOUND AND run_status NOT IN ('RUNNING', 'WAITING_APPROVAL') THEN
            RAISE EXCEPTION 'approvals can only be proposed by a RUNNING action run' USING ERRCODE = '23514';
END IF;
RETURN NEW;
END IF;

    IF
NEW.id IS DISTINCT FROM OLD.id
        OR NEW.run_id IS DISTINCT FROM OLD.run_id
        OR NEW.user_id IS DISTINCT FROM OLD.user_id
        OR NEW.repo_id IS DISTINCT FROM OLD.repo_id
        OR NEW.action_type IS DISTINCT FROM OLD.action_type
        OR NEW.title IS DISTINCT FROM OLD.title
        OR NEW.pr_number IS DISTINCT FROM OLD.pr_number
        OR NEW.body IS DISTINCT FROM OLD.body
        OR NEW.payload_sha256 IS DISTINCT FROM OLD.payload_sha256
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'approval payload is immutable' USING ERRCODE = '42501';
END IF;
    IF
OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'approval is already decided' USING ERRCODE = '23514';
END IF;
    IF
NEW.status IN ('APPROVED', 'REJECTED') AND OLD.expires_at <= ts THEN
        RAISE EXCEPTION 'approval has expired' USING ERRCODE = '23514';
END IF;
    IF
NEW.status = 'EXPIRED' AND OLD.expires_at > ts THEN
        RAISE EXCEPTION 'approval has not expired yet' USING ERRCODE = '23514';
END IF;
RETURN NEW;
END;
$function$;

CREATE TRIGGER trg_approvals_guard
    BEFORE INSERT OR
UPDATE OR
DELETE
ON approvals
    FOR EACH ROW EXECUTE FUNCTION codesentinel_approvals_guard();

CREATE TRIGGER trg_approvals_no_truncate
    BEFORE TRUNCATE ON approvals
    FOR EACH STATEMENT EXECUTE FUNCTION codesentinel_block_truncate();

COMMENT
ON COLUMN approvals.body IS
    'Exact text that will be posted to GitHub after approval (includes the CodeSentinel footer and hidden '
    'approval marker). Never write it to application logs.';
COMMENT
ON COLUMN approvals.run_kind IS
    'Generated constant ACTION: makes fk_approvals_run_owner accept ACTION runs only. Not writable.';

-- 3. Outbox
CREATE TABLE outbox
(
    id               BIGSERIAL PRIMARY KEY,
    approval_id      UUID        NOT NULL,
    payload_sha256   CHAR(64)    NOT NULL,
    status           VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempts         INT         NOT NULL DEFAULT 0,
    max_attempts     INT         NOT NULL,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    worker_id        VARCHAR(100),
    lease_expires_at TIMESTAMPTZ,
    external_id      VARCHAR(50),
    external_url     VARCHAR(500),
    last_error_code  VARCHAR(60),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,

    CONSTRAINT uq_outbox_approval UNIQUE (approval_id),

    -- the executed hash must be the approved hash (approval payload is immutable)
    CONSTRAINT fk_outbox_approval
        FOREIGN KEY (approval_id, payload_sha256) REFERENCES approvals (id, payload_sha256)
            ON DELETE RESTRICT ON UPDATE RESTRICT,

    CONSTRAINT chk_outbox_status
        CHECK (status IN ('PENDING', 'IN_PROGRESS', 'DONE', 'FAILED')),

    CONSTRAINT chk_outbox_sha256
        CHECK (payload_sha256 ~ '^[0-9a-f]{64}$'
) ,

    CONSTRAINT chk_outbox_attempts
        CHECK (attempts >= 0 AND max_attempts BETWEEN 1 AND 20 AND attempts <= max_attempts),

    -- a waiting row can always be claimed again; an exhausted row must be FAILED instead
    CONSTRAINT chk_outbox_pending_has_attempts
        CHECK (status <> 'PENDING' OR attempts < max_attempts),

    -- worker_id is a lease token: a fresh lower-case UUID for every claim, reclaim and reconciliation lease
    CONSTRAINT chk_outbox_worker_id_token
        CHECK (worker_id IS NULL
            OR worker_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),

    CONSTRAINT chk_outbox_in_progress_has_lease
        CHECK (status <> 'IN_PROGRESS' OR (worker_id IS NOT NULL AND lease_expires_at IS NOT NULL)),

    CONSTRAINT chk_outbox_lease_only_in_progress
        CHECK (status = 'IN_PROGRESS' OR (worker_id IS NULL AND lease_expires_at IS NULL)),

    CONSTRAINT chk_outbox_done_has_target
        CHECK (status <> 'DONE' OR (external_id IS NOT NULL AND external_url IS NOT NULL AND completed_at IS NOT NULL)),

    CONSTRAINT chk_outbox_target_only_done
        CHECK (status = 'DONE' OR (external_id IS NULL AND external_url IS NULL)),

    CONSTRAINT chk_outbox_completed_only_final
        CHECK ((status IN ('DONE', 'FAILED')) = (completed_at IS NOT NULL)),

    CONSTRAINT chk_outbox_failed_has_error
        CHECK (status <> 'FAILED' OR last_error_code IS NOT NULL),

    CONSTRAINT chk_outbox_external_id
        CHECK (external_id IS NULL OR length(btrim(external_id)) > 0),

    -- HTTPS only; the host is not pinned to github.com so GitHub Enterprise remains possible
    CONSTRAINT chk_outbox_external_url
        CHECK (external_url IS NULL OR external_url ~ '^https://[^/[:space:]]+/[^[:space:]]+$')
);

CREATE INDEX idx_outbox_due
    ON outbox (next_attempt_at) WHERE status = 'PENDING';

CREATE INDEX idx_outbox_lease
    ON outbox (lease_expires_at) WHERE status = 'IN_PROGRESS';

-- No two live leases share a token.
CREATE UNIQUE INDEX uq_outbox_lease_token
    ON outbox (worker_id) WHERE status = 'IN_PROGRESS';

-- Insert: only for an APPROVED approval, and only as a fresh PENDING row. An unknown approval or a mismatched
-- hash finds no row here and is rejected by fk_outbox_approval (23503).
CREATE FUNCTION codesentinel_outbox_insert_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
DECLARE
approval_status VARCHAR(20);
BEGIN
SELECT a.status
INTO approval_status
FROM approvals a
WHERE a.id = NEW.approval_id
  AND a.payload_sha256 = NEW.payload_sha256
    FOR SHARE;
IF
FOUND AND approval_status <> 'APPROVED' THEN
        RAISE EXCEPTION 'outbox rows require an APPROVED approval' USING ERRCODE = '23514';
END IF;
    IF
NEW.status <> 'PENDING' OR NEW.attempts <> 0 OR NEW.worker_id IS NOT NULL
        OR NEW.lease_expires_at IS NOT NULL OR NEW.completed_at IS NOT NULL
        OR NEW.external_id IS NOT NULL OR NEW.external_url IS NOT NULL THEN
        RAISE EXCEPTION 'a new outbox row must be PENDING with no attempts, lease or result' USING ERRCODE = '23514';
END IF;
RETURN NEW;
END;
$function$;

CREATE TRIGGER trg_outbox_insert_guard
    BEFORE INSERT
    ON outbox
    FOR EACH ROW EXECUTE FUNCTION codesentinel_outbox_insert_guard();

-- Update/delete rules (clock_timestamp() throughout; worker_id is the lease token):
--   * id, approval, payload hash, max_attempts and created_at are immutable; DONE and FAILED are final;
--   * transitions: PENDING -> PENDING | IN_PROGRESS | FAILED; IN_PROGRESS -> IN_PROGRESS | PENDING | DONE | FAILED;
--   * taking a lease that is not live (PENDING -> IN_PROGRESS, or re-leasing an expired lease) is a claim. Every
--     claim uses a new lease token, so the previous holder's token stops matching:
--       - with attempts left it adds exactly one attempt (a new delivery attempt);
--       - on an exhausted row (attempts = max_attempts) it adds none: a reconciliation-only lease, under which
--         the application may look for the marker but must never POST;
--     nothing else changes attempts;
--   * a row that is or stays IN_PROGRESS has a lease that ends in the future;
--   * a live lease is renewed only with its own token;
--   * an expired lease can never change state directly (no DONE, PENDING or FAILED): it must first be
--     re-leased with a new token.
-- That the writer holds the current token is enforced by the application's WHERE clauses.
CREATE FUNCTION codesentinel_outbox_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
DECLARE
ts             TIMESTAMPTZ := clock_timestamp();
    old_lease_live
BOOLEAN;
    is_claim
BOOLEAN;
BEGIN
    IF
TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'outbox rows cannot be deleted' USING ERRCODE = '42501';
END IF;

    IF
NEW.id IS DISTINCT FROM OLD.id
        OR NEW.approval_id IS DISTINCT FROM OLD.approval_id
        OR NEW.payload_sha256 IS DISTINCT FROM OLD.payload_sha256
        OR NEW.max_attempts IS DISTINCT FROM OLD.max_attempts
        OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'outbox approval, payload hash and limits are immutable' USING ERRCODE = '42501';
END IF;

    IF
OLD.status IN ('DONE', 'FAILED') THEN
        RAISE EXCEPTION 'outbox row % is final (%)', OLD.id, OLD.status USING ERRCODE = '23514';
END IF;

    IF
NOT ((OLD.status = 'PENDING' AND NEW.status IN ('PENDING', 'IN_PROGRESS', 'FAILED'))
         OR (OLD.status = 'IN_PROGRESS' AND NEW.status IN ('IN_PROGRESS', 'PENDING', 'DONE', 'FAILED'))) THEN
        RAISE EXCEPTION 'illegal outbox transition % -> %', OLD.status, NEW.status USING ERRCODE = '23514';
END IF;

    old_lease_live
:= OLD.status = 'IN_PROGRESS' AND OLD.lease_expires_at > ts;
    is_claim
:= NEW.status = 'IN_PROGRESS' AND NOT old_lease_live;

    IF
is_claim THEN
        IF NEW.worker_id IS NOT DISTINCT FROM OLD.worker_id THEN
            RAISE EXCEPTION 'every claim must use a new lease token (worker_id)' USING ERRCODE = '23514';
END IF;
        IF
OLD.status = 'IN_PROGRESS' AND OLD.attempts >= OLD.max_attempts THEN
            -- reconciliation-only lease on an exhausted row: no new delivery attempt
            IF NEW.attempts <> OLD.attempts THEN
                RAISE EXCEPTION 'an exhausted row can only be re-leased for reconciliation, without a new attempt'
                    USING ERRCODE = '23514';
END IF;
        ELSIF
NEW.attempts <> OLD.attempts + 1 THEN
            RAISE EXCEPTION 'a claim must count exactly one attempt' USING ERRCODE = '23514';
END IF;
    ELSIF
NEW.attempts <> OLD.attempts THEN
        RAISE EXCEPTION 'attempts change only when a row is claimed' USING ERRCODE = '23514';
END IF;

    IF
NEW.status = 'IN_PROGRESS' AND NEW.lease_expires_at <= ts THEN
        RAISE EXCEPTION 'an outbox lease must end in the future' USING ERRCODE = '23514';
END IF;

    IF
NEW.status = 'IN_PROGRESS' AND old_lease_live AND NEW.worker_id IS DISTINCT FROM OLD.worker_id THEN
        RAISE EXCEPTION 'a live lease can only be renewed with its own token' USING ERRCODE = '23514';
END IF;

    IF
OLD.status = 'IN_PROGRESS' AND NOT old_lease_live AND NEW.status <> 'IN_PROGRESS' THEN
        RAISE EXCEPTION 'outbox lease has expired; the row must be re-leased before it can change state'
            USING ERRCODE = '23514';
END IF;

    NEW.updated_at
:= ts;
RETURN NEW;
END;
$function$;

CREATE TRIGGER trg_outbox_guard
    BEFORE UPDATE OR
DELETE
ON outbox
    FOR EACH ROW EXECUTE FUNCTION codesentinel_outbox_guard();

CREATE TRIGGER trg_outbox_no_truncate
    BEFORE TRUNCATE ON outbox
    FOR EACH STATEMENT EXECUTE FUNCTION codesentinel_block_truncate();

COMMENT
ON COLUMN outbox.payload_sha256 IS
    'Must equal approvals.payload_sha256 (enforced by fk_outbox_approval); the worker re-hashes the approval '
    'payload and compares before calling GitHub.';
COMMENT
ON COLUMN outbox.worker_id IS
    'Lease token: a fresh UUID generated for every claim, reclaim and reconciliation-only lease (not a process '
    'identity). Every write by the lease holder must match it; NULL whenever the row is not IN_PROGRESS.';
COMMENT
ON COLUMN outbox.attempts IS
    'Delivery attempts: incremented by exactly one on each claim that may POST. A reconciliation-only lease on an '
    'exhausted row does not increment it and must never POST.';

-- 4. Audit log
CREATE TABLE audit_log
(
    id            BIGSERIAL PRIMARY KEY,
    occurred_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    actor_type    VARCHAR(10)  NOT NULL,
    actor_user_id BIGINT,
    action        VARCHAR(40)  NOT NULL,
    target_type   VARCHAR(30)  NOT NULL,
    target_id     VARCHAR(100) NOT NULL,
    details       JSONB        NOT NULL DEFAULT '{}'::jsonb,

    CONSTRAINT chk_audit_log_actor_type
        CHECK (actor_type IN ('USER', 'AGENT', 'SYSTEM')),

    CONSTRAINT chk_audit_log_user_actor
        CHECK (actor_type <> 'USER' OR actor_user_id IS NOT NULL),

    CONSTRAINT chk_audit_log_action_not_blank
        CHECK (length(btrim(action)) > 0),

    CONSTRAINT chk_audit_log_target_not_blank
        CHECK (length(btrim(target_type)) > 0 AND length(btrim(target_id)) > 0),

    CONSTRAINT chk_audit_log_details_object
        CHECK (jsonb_typeof(details) = 'object'),

    -- small metadata only; a body or prompt would not fit
    CONSTRAINT chk_audit_log_details_size
        CHECK (octet_length(details::text) <= 4000)
);

CREATE INDEX idx_audit_log_target
    ON audit_log (target_type, target_id);

CREATE INDEX idx_audit_log_actor
    ON audit_log (actor_user_id, occurred_at DESC);

CREATE FUNCTION codesentinel_audit_log_append_only() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
BEGIN
    RAISE
EXCEPTION 'audit_log is append-only' USING ERRCODE = '42501';
END;
$function$;

CREATE TRIGGER trg_audit_log_no_update_delete
    BEFORE UPDATE OR
DELETE
ON audit_log
    FOR EACH ROW EXECUTE FUNCTION codesentinel_audit_log_append_only();

CREATE TRIGGER trg_audit_log_no_truncate
    BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION codesentinel_audit_log_append_only();

COMMENT
ON COLUMN audit_log.details IS
    'Non-secret metadata only (ids, action type, repository, title, payload hash, URLs, error codes). '
    'Never tokens, issue bodies, prompts or model output.';

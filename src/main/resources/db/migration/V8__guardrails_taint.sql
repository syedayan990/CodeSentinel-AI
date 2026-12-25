-- ==========================================
-- V8: Guardrails - taint tracking and approval risk flags (Part 9)
-- ==========================================
--
-- agent_runs.taint_labels : what untrusted content a run's model saw (set while the run executes).
-- approvals.taint_labels  : the taint of everything a proposed write action was based on.
-- approvals.risk_flags    : risks found in the proposed text itself.
-- A proposal with INJECTION_SUSPECTED / HIDDEN_TEXT taint or any risk flag needs an explicit
-- "acknowledgeRisks": true from the human who approves it.
--
-- Additive only: V1-V7 are unchanged; existing rows get empty arrays.
--
-- Canonical label arrays: empty ('{}'), or one-dimensional with lower bound 1. PostgreSQL reports
-- array_ndims() = NULL and cardinality() = 0 for an empty array, so every shape rule below tests
-- cardinality() first and the empty column default always passes.
--
-- The V7 approval guard is replaced by a function with IDENTICAL INSERT / UPDATE / DELETE semantics
-- and SQLSTATEs, plus:
--   * INSERT: taint_labels / risk_flags must be canonical, without NULL elements or duplicates
--     (allowed values: the CHECK constraints below);
--   * UPDATE: taint_labels / risk_flags are immutable, like the payload.
-- Ownership of the ACTION run stays with V7's fk_approvals_run_owner (23503): approvals.run_kind is the
-- generated constant 'ACTION', so a REVIEW, foreign or cross-repository run never matches it.
-- trg_approvals_guard (V7: BEFORE INSERT OR UPDATE OR DELETE) keeps pointing at this function.

-- 1. agent_runs

ALTER TABLE agent_runs
    ADD COLUMN taint_labels TEXT[] NOT NULL DEFAULT '{}';

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_taint_labels
        CHECK (taint_labels <@ ARRAY['UNTRUSTED_REPO_CONTENT', 'INJECTION_SUSPECTED', 'SECRET_MASKED',
                                     'HIDDEN_TEXT']::TEXT[]);

-- Canonical shape. (A NULL element already fails chk_agent_runs_taint_labels: NULL is never contained.)
ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_taint_labels_shape
        CHECK (cardinality(taint_labels) = 0
            OR (array_ndims(taint_labels) = 1 AND array_lower(taint_labels, 1) = 1));

-- 2. approvals

ALTER TABLE approvals
    ADD COLUMN taint_labels TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN risk_flags   TEXT[] NOT NULL DEFAULT '{}';

ALTER TABLE approvals
    ADD CONSTRAINT chk_approvals_taint_labels
        CHECK (taint_labels <@ ARRAY['UNTRUSTED_REPO_CONTENT', 'INJECTION_SUSPECTED', 'SECRET_MASKED',
                                     'HIDDEN_TEXT']::TEXT[]);

ALTER TABLE approvals
    ADD CONSTRAINT chk_approvals_risk_flags
        CHECK (risk_flags <@ ARRAY['EXTERNAL_LINK', 'IMAGE_EMBED', 'MENTION', 'INJECTION_TEXT',
                                   'HIDDEN_TEXT']::TEXT[]);

-- 3. Approval guard: V7 semantics and SQLSTATEs unchanged, plus the Part 9 rules above.
CREATE OR REPLACE FUNCTION codesentinel_approvals_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$function$
DECLARE
    ts         TIMESTAMPTZ := clock_timestamp();
    run_status VARCHAR(30);
BEGIN
    -- ---------------------------------------------------------------- DELETE (V7)
    -- Only OLD is a valid row here; NEW is never read.
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'approvals cannot be deleted' USING ERRCODE = '42501';
    END IF;

    -- ---------------------------------------------------------------- INSERT
    -- Only NEW is a valid row here; OLD is never read.
    IF TG_OP = 'INSERT' THEN
        -- V7
        IF NEW.status <> 'PENDING' OR NEW.decided_by IS NOT NULL OR NEW.decided_at IS NOT NULL THEN
            RAISE EXCEPTION 'a new approval must be PENDING and undecided' USING ERRCODE = '23514';
        END IF;
        IF NEW.expires_at <= ts THEN
            RAISE EXCEPTION 'a new approval must not already be expired' USING ERRCODE = '23514';
        END IF;

        -- Part 9: canonical label arrays. The NULL test comes first: the shape tests below evaluate to
        -- NULL (and so would not raise) for a NULL array.
        IF NEW.taint_labels IS NULL OR NEW.risk_flags IS NULL THEN
            RAISE EXCEPTION 'approval taint_labels and risk_flags must not be NULL' USING ERRCODE = '23514';
        END IF;
        IF (cardinality(NEW.taint_labels) > 0 AND array_ndims(NEW.taint_labels) <> 1)
            OR (cardinality(NEW.risk_flags) > 0 AND array_ndims(NEW.risk_flags) <> 1) THEN
            RAISE EXCEPTION 'approval taint_labels and risk_flags must be one-dimensional' USING ERRCODE = '23514';
        END IF;
        IF (cardinality(NEW.taint_labels) > 0 AND array_lower(NEW.taint_labels, 1) <> 1)
            OR (cardinality(NEW.risk_flags) > 0 AND array_lower(NEW.risk_flags, 1) <> 1) THEN
            RAISE EXCEPTION 'approval taint_labels and risk_flags must start at index 1' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM unnest(NEW.taint_labels) AS l WHERE l IS NULL)
            OR EXISTS (SELECT 1 FROM unnest(NEW.risk_flags) AS f WHERE f IS NULL) THEN
            RAISE EXCEPTION 'approval taint_labels and risk_flags must not contain NULL' USING ERRCODE = '23514';
        END IF;
        IF cardinality(NEW.taint_labels) <> (SELECT count(DISTINCT l) FROM unnest(NEW.taint_labels) AS l)
            OR cardinality(NEW.risk_flags) <> (SELECT count(DISTINCT f) FROM unnest(NEW.risk_flags) AS f) THEN
            RAISE EXCEPTION 'approval taint_labels and risk_flags must not contain duplicates' USING ERRCODE = '23514';
        END IF;

        -- V7: a foreign, cross-repository or REVIEW run finds no row here and is rejected by
        -- fk_approvals_run_owner (23503)
        SELECT r.status
        INTO run_status
        FROM agent_runs r
        WHERE r.id = NEW.run_id
          AND r.user_id = NEW.user_id
          AND r.repo_id = NEW.repo_id
          AND r.run_kind = 'ACTION'
            FOR SHARE;
        IF FOUND AND run_status NOT IN ('RUNNING', 'WAITING_APPROVAL') THEN
            RAISE EXCEPTION 'approvals can only be proposed by a RUNNING action run' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    -- ---------------------------------------------------------------- UPDATE
    -- Unreachable while the trigger is BEFORE INSERT OR UPDATE OR DELETE; refuses any future misuse.
    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'unexpected operation % on approvals', TG_OP USING ERRCODE = '42501';
    END IF;

    -- V7 immutable payload, plus the Part 9 label arrays
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.run_id IS DISTINCT FROM OLD.run_id
        OR NEW.user_id IS DISTINCT FROM OLD.user_id
        OR NEW.repo_id IS DISTINCT FROM OLD.repo_id
        OR NEW.action_type IS DISTINCT FROM OLD.action_type
        OR NEW.title IS DISTINCT FROM OLD.title
        OR NEW.pr_number IS DISTINCT FROM OLD.pr_number
        OR NEW.body IS DISTINCT FROM OLD.body
        OR NEW.payload_sha256 IS DISTINCT FROM OLD.payload_sha256
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
        OR NEW.taint_labels IS DISTINCT FROM OLD.taint_labels
        OR NEW.risk_flags IS DISTINCT FROM OLD.risk_flags THEN
        RAISE EXCEPTION 'approval payload is immutable' USING ERRCODE = '42501';
    END IF;
    -- V7 decision and expiry rules
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'approval is already decided' USING ERRCODE = '23514';
    END IF;
    IF NEW.status IN ('APPROVED', 'REJECTED') AND OLD.expires_at <= ts THEN
        RAISE EXCEPTION 'approval has expired' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'EXPIRED' AND OLD.expires_at > ts THEN
        RAISE EXCEPTION 'approval has not expired yet' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$function$;

COMMENT ON COLUMN agent_runs.taint_labels IS
    'Untrusted content the run''s model saw: UNTRUSTED_REPO_CONTENT, INJECTION_SUSPECTED, SECRET_MASKED, HIDDEN_TEXT. '
    'Empty, or one-dimensional starting at index 1.';
COMMENT ON COLUMN approvals.taint_labels IS
    'Taint of everything the proposed action was based on (same values as agent_runs.taint_labels). Immutable.';
COMMENT ON COLUMN approvals.risk_flags IS
    'Risks in the proposed text: EXTERNAL_LINK, IMAGE_EMBED, MENTION, INJECTION_TEXT, HIDDEN_TEXT. Immutable.';

-- ==========================================
-- V5: Read-only agent PR-review runs and their tool steps
-- ==========================================
--
-- Ownership: a run's (repo_id, user_id) must match the repository's owner, enforced by a
-- composite foreign key to repos (id, user_id). repos.id is already the primary key, so the
-- new unique constraint below never rejects existing rows; it exists only so PostgreSQL can
-- accept the composite foreign key.
--
-- Retention: agent history is kept. A repository or user that still has agent runs cannot be
-- deleted (ON DELETE RESTRICT); deleting a run deliberately removes its steps (CASCADE).
--
-- Privacy: no raw tool output, diffs, source code, tokens or credentials are stored. Steps
-- record only the size of a tool's output.

-- 1. Target for the ownership foreign key
ALTER TABLE repos
    ADD CONSTRAINT uq_repos_id_user UNIQUE (id, user_id);


-- 2. Agent runs
CREATE TABLE agent_runs
(
    id           UUID         PRIMARY KEY,
    user_id      BIGINT       NOT NULL,
    repo_id      BIGINT       NOT NULL,
    goal         VARCHAR(500) NOT NULL,
    pr_number    INT          NOT NULL,
    status       VARCHAR(30)  NOT NULL,
    max_steps    INT          NOT NULL,
    steps_used   INT          NOT NULL DEFAULT 0,
    total_tokens INT,
    model        VARCHAR(100),
    result       JSONB,
    error_code   VARCHAR(60),
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,
    finished_at  TIMESTAMPTZ,

    CONSTRAINT fk_agent_runs_user
        FOREIGN KEY (user_id) REFERENCES users (id)
            ON DELETE RESTRICT,

    CONSTRAINT fk_agent_runs_repo_owner
        FOREIGN KEY (repo_id, user_id) REFERENCES repos (id, user_id)
            ON DELETE RESTRICT ON UPDATE RESTRICT,

    CONSTRAINT chk_agent_runs_status
        CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'INCOMPLETE',
                          'STEP_LIMIT_REACHED', 'BUDGET_EXCEEDED', 'FAILED')),

    CONSTRAINT chk_agent_runs_max_steps
        CHECK (max_steps BETWEEN 1 AND 15),

    CONSTRAINT chk_agent_runs_steps_used
        CHECK (steps_used BETWEEN 0 AND max_steps),

    CONSTRAINT chk_agent_runs_pr_number
        CHECK (pr_number > 0),

    CONSTRAINT chk_agent_runs_total_tokens
        CHECK (total_tokens IS NULL OR total_tokens >= 0),

    -- trims spaces, tabs, carriage returns and newlines, so whitespace-only goals are rejected
    CONSTRAINT chk_agent_runs_goal_not_blank
        CHECK (length(btrim(goal, E' \t\r\n')) > 0)
);

-- A user's run history, newest first
CREATE INDEX idx_agent_runs_user_created
    ON agent_runs (user_id, created_at DESC);

-- A repository's review history, newest first; also serves the RESTRICT check when a repo is deleted
CREATE INDEX idx_agent_runs_repo_created
    ON agent_runs (repo_id, created_at DESC);

COMMENT ON COLUMN agent_runs.goal IS
    'User-supplied review goal. Treat as user content: never write it to application logs.';
COMMENT ON COLUMN agent_runs.result IS
    'Structured review findings only. Must never contain GitHub tokens, secrets, decrypted credentials, '
    'complete diffs or raw tool output.';


-- 3. Agent steps (one row per tool execution: inserted as STARTED, then updated in place)
CREATE TABLE agent_steps
(
    id           BIGSERIAL   PRIMARY KEY,
    run_id       UUID        NOT NULL,
    step_no      INT         NOT NULL,
    tool         VARCHAR(50) NOT NULL,
    input        JSONB       NOT NULL,
    status       VARCHAR(20) NOT NULL,
    output_chars INT,
    error_code   VARCHAR(60),
    started_at   TIMESTAMPTZ NOT NULL,
    duration_ms  INT,

    CONSTRAINT fk_agent_steps_run
        FOREIGN KEY (run_id) REFERENCES agent_runs (id)
            ON DELETE CASCADE,

    -- also the index for looking up a run's steps in order
    CONSTRAINT uq_agent_steps_run_step UNIQUE (run_id, step_no),

    CONSTRAINT chk_agent_steps_status
        CHECK (status IN ('STARTED', 'OK', 'ERROR', 'REJECTED', 'INTERRUPTED')),

    CONSTRAINT chk_agent_steps_step_no
        CHECK (step_no > 0),

    CONSTRAINT chk_agent_steps_output_chars
        CHECK (output_chars IS NULL OR output_chars >= 0),

    CONSTRAINT chk_agent_steps_duration_ms
        CHECK (duration_ms IS NULL OR duration_ms >= 0)
);

COMMENT ON COLUMN agent_steps.input IS
    'Sanitized, allowlisted tool-input metadata only. The application must sanitize before saving; '
    'this column does not redact anything. Must never contain GitHub tokens, secrets, decrypted '
    'credentials, raw source code, complete diffs or sensitive raw tool output.';
COMMENT ON COLUMN agent_steps.output_chars IS
    'Size of the tool output in characters. The output itself is never stored.';

CREATE TABLE answer_cache
(
    id                 BIGSERIAL PRIMARY KEY,
    repo_id            BIGINT      NOT NULL REFERENCES repos (id) ON DELETE CASCADE,
    commit_sha         VARCHAR(40) NOT NULL,
    question_hash      CHAR(64)    NOT NULL,
    guard_hash         CHAR(64)    NOT NULL,
    question_embedding vector(1536) NOT NULL,
    answer_json        JSONB       NOT NULL,
    model              VARCHAR(100),
    hits               INT         NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at         TIMESTAMPTZ NOT NULL,

    CONSTRAINT uq_answer_cache_question UNIQUE (repo_id, commit_sha, question_hash),
    CONSTRAINT chk_answer_cache_hits CHECK (hits >= 0),
    CONSTRAINT chk_answer_cache_expiry CHECK (expires_at > created_at),

    CONSTRAINT chk_answer_cache_commit_sha
        CHECK (commit_sha ~ '^[0-9a-f]{40}$'
) ,
    CONSTRAINT chk_answer_cache_question_hash
        CHECK (question_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_answer_cache_guard_hash
        CHECK (guard_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_answer_cache_model
        CHECK (model IS NULL OR length(btrim(model)) > 0),

    -- NULL-safe: jsonb_typeof of a missing key is NULL, and "IS NOT DISTINCT FROM" never yields NULL.
    CONSTRAINT chk_answer_cache_answer_json
        CHECK (jsonb_typeof(answer_json) = 'object'
            AND jsonb_typeof(answer_json -> 'answer') IS NOT DISTINCT FROM 'string'
            AND jsonb_typeof(answer_json -> 'found') IS NOT DISTINCT FROM 'boolean'
            AND jsonb_typeof(answer_json -> 'grounded') IS NOT DISTINCT FROM 'boolean'
            AND jsonb_typeof(answer_json -> 'citations') IS NOT DISTINCT FROM 'array'
            AND (NOT answer_json ? 'model'
                OR jsonb_typeof(answer_json -> 'model') IN ('string', 'null'))
            AND NOT jsonb_path_exists(answer_json, '$.citations[*] ? (@.type() != "object")'))
);

-- Lookups always filter by repository, commit and guard; the few rows left are ranked by exact distance.
CREATE INDEX idx_answer_cache_lookup
    ON answer_cache (repo_id, commit_sha, guard_hash, expires_at);

CREATE INDEX idx_answer_cache_repo_created
    ON answer_cache (repo_id, created_at DESC);

ALTER TABLE agent_runs
    ADD COLUMN token_budget INT;

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_token_budget
        CHECK (token_budget IS NULL OR token_budget BETWEEN 8000 AND 1000000);

COMMENT
ON TABLE answer_cache IS
    'Part 10 semantic answer cache. No question text: hashes + embedding only. Rows of old commits are pruned.';
COMMENT
ON COLUMN answer_cache.commit_sha IS
    'Indexed commit: lower-case hex SHA-1 only (SHA-256 deferred). A new index has a new commit, so old answers are never served.';
COMMENT
ON COLUMN answer_cache.answer_json IS
    'Serialized CachedAnswer: {answer, found, grounded, citations[], model}. Final, already sanitized answer.';
COMMENT
ON COLUMN agent_runs.token_budget IS
    'Optional per-run token budget (maxTokens), 8000..1000000; NULL = app.agent.max-total-tokens. 8000 is the measured minimum for the largest accepted first agent call plus one tool round.';

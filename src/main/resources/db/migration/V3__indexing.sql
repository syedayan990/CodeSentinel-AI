-- ==========================================
-- V3: Repository indexing infrastructure
-- ==========================================

-- 1. Indexing jobs
CREATE TABLE index_jobs
(
    id              BIGSERIAL PRIMARY KEY,
    repo_id         BIGINT      NOT NULL REFERENCES repos (id) ON DELETE CASCADE,
    user_id         BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    status          VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    phase           VARCHAR(20),
    commit_sha      VARCHAR(40),
    total_files     INT         NOT NULL DEFAULT 0,
    processed_files INT         NOT NULL DEFAULT 0,
    chunks_created  INT         NOT NULL DEFAULT 0,
    error_message   TEXT,
    started_at      TIMESTAMPTZ,
    finished_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    version         BIGINT      NOT NULL DEFAULT 0,

    CONSTRAINT chk_index_jobs_status
        CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'FAILED')),

    CONSTRAINT chk_index_jobs_phase
        CHECK (phase IS NULL OR phase IN ('FETCHING', 'EMBEDDING', 'SAVING')),

    CONSTRAINT chk_index_jobs_progress
        CHECK (
            total_files >= 0
                AND processed_files >= 0
                AND chunks_created >= 0
                AND processed_files <= total_files
            )
);

CREATE UNIQUE INDEX uq_index_jobs_one_active_per_repo
    ON index_jobs (repo_id) WHERE status IN ('QUEUED', 'RUNNING');

CREATE INDEX idx_index_jobs_user_id
    ON index_jobs (user_id);


-- 2. Code chunks with vector embeddings
CREATE TABLE code_chunks
(
    id              BIGSERIAL PRIMARY KEY,
    repo_id         BIGINT       NOT NULL REFERENCES repos (id) ON DELETE CASCADE,
    file_path       TEXT         NOT NULL,
    language        VARCHAR(20)  NOT NULL,
    chunk_type      VARCHAR(20)  NOT NULL,
    symbol_name     TEXT,
    start_line      INT          NOT NULL,
    end_line        INT          NOT NULL,
    content         TEXT         NOT NULL,
    content_hash    CHAR(64)     NOT NULL,
    commit_sha      VARCHAR(40)  NOT NULL,
    embedding_model VARCHAR(100) NOT NULL,
    embedding       vector(1536) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT chk_code_chunks_lines
        CHECK (start_line >= 1 AND end_line >= start_line)
);

CREATE INDEX idx_code_chunks_repo_id
    ON code_chunks (repo_id);

CREATE INDEX idx_code_chunks_embedding_hnsw
    ON code_chunks USING hnsw (embedding vector_cosine_ops);


-- 3. Code symbols
CREATE TABLE symbols
(
    id          BIGSERIAL PRIMARY KEY,
    repo_id     BIGINT      NOT NULL REFERENCES repos (id) ON DELETE CASCADE,
    name        TEXT        NOT NULL,
    kind        VARCHAR(20) NOT NULL,
    parent_name TEXT,
    file_path   TEXT        NOT NULL,
    line_number INT         NOT NULL,
    signature   TEXT,

    CONSTRAINT chk_symbols_line_number
        CHECK (line_number >= 1)
);

CREATE INDEX idx_symbols_repo_lower_name
    ON symbols (repo_id, lower(name));

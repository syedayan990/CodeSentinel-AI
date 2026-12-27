-- ==========================================
-- V12: index job reporting (Phase J) + embedding reuse lookup
-- ==========================================
--
-- index_jobs.skipped_sample   : up to 50 repository paths (no contents) of the files the max-files cap left out.
-- index_jobs.skipped_binary   : files skipped because their bytes were binary (NUL bytes / control characters).
-- index_jobs.chunks_reused    : chunks whose stored embedding was reused (same repo, same model, same content hash).
-- index_jobs.chunks_embedded  : chunks sent to the embedding provider by this job.
-- index_jobs.embedding_tokens : embedding tokens charged for this job (provider usage when reported, else estimate).
-- idx_code_chunks_reuse       : lookup of reusable vectors by (repo_id, embedding_model, content_hash).
--
-- Additive only: V1-V11 are unchanged; existing jobs get empty / 0 (constant defaults on ADD COLUMN).
-- Flyway runs this in a transaction, so the index is built without CONCURRENTLY (brief write lock on code_chunks).

ALTER TABLE index_jobs
    ADD COLUMN skipped_sample   TEXT[]  NOT NULL DEFAULT '{}',
    ADD COLUMN skipped_binary   INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN chunks_reused    INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN chunks_embedded  INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN embedding_tokens BIGINT  NOT NULL DEFAULT 0;

ALTER TABLE index_jobs ADD CONSTRAINT chk_index_jobs_reuse_counts
    CHECK (skipped_binary >= 0 AND chunks_reused >= 0 AND chunks_embedded >= 0
           AND embedding_tokens >= 0 AND cardinality(skipped_sample) <= 50);

CREATE INDEX idx_code_chunks_reuse ON code_chunks (repo_id, embedding_model, content_hash);

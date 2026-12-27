-- ==========================================
-- V11: index job file-cap reporting
-- ==========================================
--
-- index_jobs.skipped_files : eligible files (IndexableFiles policy, size limit passed) that were not indexed because
--                            app.indexing.max-files was reached.
-- index_jobs.limit_reached : true when skipped_files > 0.
--
-- Additive only: V1-V10 are unchanged; existing jobs get 0 / false (constant defaults on ADD COLUMN).

ALTER TABLE index_jobs
    ADD COLUMN skipped_files INTEGER NOT NULL DEFAULT 0;

ALTER TABLE index_jobs
    ADD COLUMN limit_reached BOOLEAN NOT NULL DEFAULT FALSE;

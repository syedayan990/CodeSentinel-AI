-- ==========================================
-- V6: Worker ownership leases for agent runs (multi-instance safe execution and recovery)
-- ==========================================
--
-- A run is executed by exactly one worker: claiming sets status RUNNING together with worker_id and
-- lease_expires_at in one conditional UPDATE, the worker renews the lease while it runs, and every later
-- write (steps, terminal status) is conditional on still being the owner. A crashed worker's run becomes
-- recoverable only after its lease has expired.
--
-- Additive only: V1-V5 are unchanged. The ownership CHECK is NOT VALID, so rows written before V6 are not
-- rewritten or re-checked here; every new or updated row must satisfy it.

ALTER TABLE agent_runs
    ADD COLUMN worker_id        VARCHAR(100),
    ADD COLUMN lease_expires_at TIMESTAMPTZ;

ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_worker_id_not_blank
        CHECK (worker_id IS NULL OR length(btrim(worker_id)) > 0);

-- A RUNNING run always has an owner and a lease.
ALTER TABLE agent_runs
    ADD CONSTRAINT chk_agent_runs_running_has_lease
        CHECK (status <> 'RUNNING' OR (worker_id IS NOT NULL AND lease_expires_at IS NOT NULL)) NOT VALID;

-- Recovery scans: RUNNING runs by lease expiry, QUEUED runs by age.
CREATE INDEX idx_agent_runs_running_lease
    ON agent_runs (lease_expires_at)
    WHERE status = 'RUNNING';

CREATE INDEX idx_agent_runs_queued_created
    ON agent_runs (created_at)
    WHERE status = 'QUEUED';

COMMENT ON COLUMN agent_runs.worker_id IS
    'Identity of the worker that owns a RUNNING run (host, process and random suffix). Not a secret.';
COMMENT ON COLUMN agent_runs.lease_expires_at IS
    'Ownership lease. Renewed by the owning worker; once it has passed, another worker may recover the run.';

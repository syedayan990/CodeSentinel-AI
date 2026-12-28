import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  connectRepo as apiConnectRepo,
  disconnectRepo as apiDisconnectRepo,
  decideApproval as apiDecideApproval,
  getApproval,
  getIndexJob,
  listApprovals,
  listConnectedRepos,
  listGitHubRepos,
  startIndexing as apiStartIndexing,
} from '../services/codesentinelApi';
import { WorkspaceContext } from './workspaceStore';

/*
 * Authenticated workspace: everything comes from the CodeSentinel API, nothing is invented.
 *
 *  - Repositories: GET /api/repos. RepoResponse has no language, last indexed commit or latest job,
 *    so those are not shown unless this tab started the job (POST /api/repos/{id}/index returns it).
 *  - Index jobs: polled with GET /api/index-jobs/{id} while this tab holds the id. The ids live in
 *    memory only: after a reload there is no endpoint to find a repository's latest job again.
 *  - Approvals: GET /api/approvals?status=... per filter, GET /api/approvals/{id}, POST decisions.
 *  - Notifications: there is no backend feed, so there are none.
 *
 * On an API failure the error is shown; there is never a fallback to sample data.
 */

const JOB_POLL_MS = 1500;
const JOB_POLL_MAX_BACKOFF_MS = 15000;
const REPOS_REFRESH_MS = 5000;
const PENDING_REFRESH_MS = 60000;
const EXECUTION_POLL_MS = 3000;
const EXECUTION_POLL_LIMIT = 40;

const ACTIVE_JOB = new Set(['QUEUED', 'RUNNING']);
const OPEN_EXECUTION = new Set(['PENDING', 'IN_PROGRESS']);

function errorInfo(error) {
  return {
    status: error?.status ?? 0,
    code: error?.code ?? 'UNKNOWN_ERROR',
    message: error?.message ?? 'Something went wrong.',
    retryAfterSeconds: error?.retryAfterSeconds ?? null,
  };
}

export function LiveWorkspaceProvider({ children }) {
  const [repoList, setRepoList] = useState([]);
  const [reposStatus, setReposStatus] = useState('loading');
  const [reposError, setReposError] = useState(null);
  const [jobs, setJobs] = useState({}); // repoId -> IndexJobResponse started from this tab
  const [jobErrors, setJobErrors] = useState({}); // repoId -> polling problem
  const [indexingRepoIds, setIndexingRepoIds] = useState(() => new Set());
  const [selectedRepoId, setSelectedRepoId] = useState(null);

  const [approvalFilter, setApprovalFilter] = useState('PENDING');
  const [approvalState, setApprovalState] = useState({ filter: null, items: [], status: 'loading', error: null });
  const [pendingCount, setPendingCount] = useState(null);

  const alive = useRef(true);
  const timers = useRef(new Set());
  const controllers = useRef(new Set());
  const hasRepos = useRef(false);
  const filterRef = useRef(approvalFilter);

  useEffect(() => {
    alive.current = true;
    const t = timers.current;
    const c = controllers.current;
    return () => {
      alive.current = false;
      t.forEach(clearTimeout);
      t.clear();
      c.forEach((controller) => controller.abort());
      c.clear();
    };
  }, []);

  const later = useCallback((fn, ms) => {
    const id = setTimeout(() => {
      timers.current.delete(id);
      if (alive.current) fn();
    }, ms);
    timers.current.add(id);
  }, []);

  /** Runs one request with an abort controller that is cancelled when the provider unmounts. */
  const call = useCallback(async (fn) => {
    const controller = new AbortController();
    controllers.current.add(controller);
    try {
      return await fn({ signal: controller.signal });
    } finally {
      controllers.current.delete(controller);
    }
  }, []);

  // ---------------------------------------------------------------- repositories

  const reloadRepos = useCallback(async () => {
    if (!hasRepos.current) setReposStatus('loading');
    try {
      const list = await call((o) => listConnectedRepos(o));
      if (!alive.current) return;
      hasRepos.current = true;
      setRepoList(Array.isArray(list) ? list : []);
      setReposStatus('ready');
      setReposError(null);
    } catch (error) {
      if (error?.name === 'AbortError' || !alive.current) return;
      setReposError(errorInfo(error));
      // Keep what was already shown (with the error beside it); never substitute sample data.
      setReposStatus(hasRepos.current ? 'ready' : 'error');
    }
  }, [call]);

  useEffect(() => {
    // Initial load when the authenticated session starts (the provider is keyed per session).
    reloadRepos();
  }, [reloadRepos]);

  const pollJob = useCallback(
    (repoId, jobId, failures = 0) => {
      later(async () => {
        try {
          const job = await call((o) => getIndexJob(jobId, o));
          if (!alive.current) return;
          setJobs((all) => ({ ...all, [repoId]: job }));
          setJobErrors((all) => ({ ...all, [repoId]: null }));
          if (ACTIVE_JOB.has(job?.status)) pollJob(repoId, jobId, 0);
          else reloadRepos();
        } catch (error) {
          if (error?.name === 'AbortError' || !alive.current) return;
          setJobErrors((all) => ({ ...all, [repoId]: errorInfo(error) }));
          // 404/401/403 will not get better by asking again; anything else is retried with backoff.
          if (![401, 403, 404].includes(error?.status)) {
            pollJob(repoId, jobId, failures + 1);
          }
        }
      }, failures ? Math.min(JOB_POLL_MAX_BACKOFF_MS, JOB_POLL_MS * 2 ** failures) : JOB_POLL_MS);
    },
    [call, later, reloadRepos],
  );

  const startIndexing = useCallback(
    async (repo) => {
      setIndexingRepoIds((s) => new Set(s).add(repo.id));
      try {
        const job = await call((o) => apiStartIndexing(repo.id, o));
        if (!alive.current) return { ok: false };
        setJobs((all) => ({ ...all, [repo.id]: job }));
        setJobErrors((all) => ({ ...all, [repo.id]: null }));
        if (ACTIVE_JOB.has(job?.status)) pollJob(repo.id, job.id);
        else reloadRepos();
        return { ok: true, job };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        return { ok: false, error: errorInfo(error) };
      } finally {
        if (alive.current) {
          setIndexingRepoIds((s) => {
            const next = new Set(s);
            next.delete(repo.id);
            return next;
          });
        }
      }
    },
    [call, pollJob, reloadRepos],
  );

  const connectRepo = useCallback(
    async (fullName) => {
      try {
        const repo = await call((o) => apiConnectRepo(fullName, o));
        if (!alive.current) return { ok: false };
        setRepoList((list) => [repo, ...list.filter((r) => r.id !== repo.id)]);
        return { ok: true, repo };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        return { ok: false, error: { ...errorInfo(error), fieldErrors: error?.fieldErrors ?? null } };
      }
    },
    [call],
  );

  const loadGitHubRepos = useCallback((page = 1, options) => listGitHubRepos(page, options), []);

  // A repository can be INDEXING because of a webhook push or a job started before a reload. Its
  // progress cannot be read (no latest-job endpoint), but its status can: refresh the list until it settles.
  const untrackedIndexing = repoList.some((r) => r.status === 'INDEXING' && !ACTIVE_JOB.has(jobs[r.id]?.status));
  useEffect(() => {
    if (!untrackedIndexing) return undefined;
    const id = setInterval(() => reloadRepos(), REPOS_REFRESH_MS);
    return () => clearInterval(id);
  }, [untrackedIndexing, reloadRepos]);

  const repos = useMemo(
    () =>
      repoList.map((r) => {
        // a job followed in this tab wins; otherwise the newest job the API returned with the list (Phase K latestJob)
        const job = jobs[r.id] ?? r.latestJob ?? null;
        return {
          ...r,
          lastJob: job,
          jobError: jobErrors[r.id] ?? null,
          status: job && ACTIVE_JOB.has(job.status) ? 'INDEXING' : r.status,
        };
      }),
    [repoList, jobs, jobErrors],
  );

  const selectedRepo = repos.find((r) => r.id === selectedRepoId) ?? repos.find((r) => r.status === 'READY') ?? repos[0] ?? null;

  // ---------------------------------------------------------------- approvals

  const refreshPending = useCallback(async () => {
    try {
      const list = await call((o) => listApprovals({ status: 'PENDING' }, o));
      if (!alive.current) return;
      setPendingCount(Array.isArray(list) ? list.length : null);
      if (filterRef.current === 'PENDING') setApprovalState({ filter: 'PENDING', items: list ?? [], status: 'ready', error: null });
    } catch (error) {
      if (error?.name === 'AbortError' || !alive.current) return;
      setPendingCount(null);
    }
  }, [call]);

  const loadApprovals = useCallback(
    async (filter) => {
      setApprovalState((s) => ({ ...s, status: 'loading', error: null, filter }));
      try {
        const list = await call((o) => listApprovals(filter === 'ALL' ? {} : { status: filter }, o));
        if (!alive.current || filterRef.current !== filter) return;
        setApprovalState({ filter, items: Array.isArray(list) ? list : [], status: 'ready', error: null });
        if (filter === 'PENDING') setPendingCount(Array.isArray(list) ? list.length : null);
      } catch (error) {
        if (error?.name === 'AbortError' || !alive.current || filterRef.current !== filter) return;
        setApprovalState({ filter, items: [], status: 'error', error: errorInfo(error) });
      }
    },
    [call],
  );

  useEffect(() => {
    filterRef.current = approvalFilter;
    // Fetch the list for the selected filter (the backend filters, so counts are exact).
    loadApprovals(approvalFilter);
  }, [approvalFilter, loadApprovals]);

  useEffect(() => {
    if (approvalFilter === 'PENDING') return undefined;
    refreshPending();
    return undefined;
  }, [approvalFilter, refreshPending]);

  useEffect(() => {
    // Approvals expire on the server (24h TTL, swept every minute); keep the badge honest.
    const id = setInterval(() => refreshPending(), PENDING_REFRESH_MS);
    return () => clearInterval(id);
  }, [refreshPending]);

  const upsertApproval = useCallback((approval) => {
    if (!approval?.id) return;
    setApprovalState((s) => ({ ...s, items: s.items.map((a) => (a.id === approval.id ? approval : a)) }));
  }, []);

  const refreshApproval = useCallback(
    async (id) => {
      try {
        const approval = await call((o) => getApproval(id, o));
        if (alive.current) upsertApproval(approval);
        return { ok: true, approval };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        return { ok: false, error: errorInfo(error) };
      }
    },
    [call, upsertApproval],
  );

  // After an approval, the outbox posts asynchronously: follow its execution state for a while.
  const watchExecution = useCallback(
    (id, attempt = 0) => {
      if (attempt >= EXECUTION_POLL_LIMIT) return;
      later(async () => {
        const result = await refreshApproval(id);
        const execution = result.approval?.execution;
        if (result.ok && result.approval?.status === 'APPROVED' && (!execution || OPEN_EXECUTION.has(execution.status))) {
          watchExecution(id, attempt + 1);
        } else if (!result.ok && result.error && ![401, 403, 404].includes(result.error.status)) {
          watchExecution(id, attempt + 1);
        }
      }, EXECUTION_POLL_MS);
    },
    [later, refreshApproval],
  );

  const decideApproval = useCallback(
    async (id, decision, { acknowledgeRisks = false } = {}) => {
      try {
        const result = await call((o) => apiDecideApproval(id, decision, acknowledgeRisks, o));
        if (!alive.current) return { ok: false };
        const approval = result?.approval;
        upsertApproval(approval);
        refreshPending();
        if (approval?.status === 'APPROVED' && (!approval.execution || OPEN_EXECUTION.has(approval.execution.status))) watchExecution(id);
        return { ok: true, approval, alreadyDecided: Boolean(result?.alreadyDecided) };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        // The proposal may have changed (expired, decided elsewhere): show its current state.
        if (error?.status === 409 && !['RISK_ACKNOWLEDGEMENT_REQUIRED', 'SCOPE_UPGRADE_REQUIRED'].includes(error.code)) {
          refreshApproval(id);
          refreshPending();
        }
        return {
          ok: false,
          error: {
            ...errorInfo(error),
            taintLabels: error?.taintLabels ?? [],
            riskFlags: error?.riskFlags ?? [],
            requiredScope: error?.requiredScope ?? null,
            upgradeUrl: error?.upgradeUrl ?? null,
          },
        };
      }
    },
    [call, upsertApproval, refreshPending, watchExecution, refreshApproval],
  );

  const reloadApprovals = useCallback(() => loadApprovals(filterRef.current), [loadApprovals]);
  const markNotificationsRead = useCallback(() => {}, []);

  const approvals = useMemo(() => (approvalState.filter === approvalFilter ? approvalState.items : []), [approvalState, approvalFilter]);
  const approvalCounts = useMemo(() => {
    const counts = {};
    if (pendingCount != null) counts.PENDING = pendingCount;
    if (approvalState.status === 'ready' && approvalState.filter === approvalFilter && approvalFilter !== 'PENDING') {
      counts[approvalFilter] = approvalState.items.length;
    }
    return counts;
  }, [pendingCount, approvalState, approvalFilter]);
  const notifications = useMemo(() => [], []);

  /** Phase K: DELETE /api/repos/{id} (soft disconnect); the row disappears. 409 REPO_BUSY while indexing or reviewing. */
  const disconnectRepo = useCallback(
    async (repo) => {
      try {
        await call((o) => apiDisconnectRepo(repo.id, o));
        if (!alive.current) return { ok: false };
        setRepoList((list) => list.filter((r) => r.id !== repo.id));
        setJobs((all) => {
          const next = { ...all };
          delete next[repo.id];
          return next;
        });
        return { ok: true };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        return { ok: false, error: errorInfo(error) };
      }
    },
    [call],
  );

  const value = useMemo(
    () => ({
      isLive: true,
      repos,
      reposStatus,
      reposError,
      reloadRepos,
      selectedRepo,
      setSelectedRepoId,
      indexingRepoIds,
      startIndexing,
      connectRepo,
      disconnectRepo,
      loadGitHubRepos,
      approvals,
      approvalFilter,
      setApprovalFilter,
      approvalsStatus: approvalState.filter === approvalFilter ? approvalState.status : 'loading',
      approvalsError: approvalState.filter === approvalFilter ? approvalState.error : null,
      reloadApprovals,
      refreshApproval,
      approvalCounts,
      pendingApprovals: pendingCount,
      decideApproval,
      notifications,
      notificationsAvailable: false,
      markNotificationsRead,
    }),
    [
      repos,
      reposStatus,
      reposError,
      reloadRepos,
      selectedRepo,
      indexingRepoIds,
      startIndexing,
      connectRepo,
      disconnectRepo,
      loadGitHubRepos,
      approvals,
      approvalFilter,
      approvalState,
      reloadApprovals,
      refreshApproval,
      approvalCounts,
      pendingCount,
      decideApproval,
      notifications,
      markNotificationsRead,
    ],
  );

  return <WorkspaceContext.Provider value={value}>{children}</WorkspaceContext.Provider>;
}

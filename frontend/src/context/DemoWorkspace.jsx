import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { DEMO_GITHUB_REPOS, DEMO_REPOS } from '../data/repos';
import { DEMO_APPROVALS } from '../data/approvals';
import { DEMO_NOTIFICATIONS } from '../data/activity';
import { WorkspaceContext } from './workspaceStore';

/*
 * DEMO workspace: repositories, simulated indexing, approvals and notifications.
 * Everything here is sample data local to this browser tab. Nothing is sent to the backend or to
 * GitHub, and this provider imports no API module at all.
 */

const PHASES = ['FETCHING', 'EMBEDDING', 'SAVING'];
// Slow enough that a running job is still visible when you arrive on the dashboard.
const TICK_MS = 900;
const ALL_STATUSES = ['PENDING', 'APPROVED', 'REJECTED', 'EXPIRED'];

function randomSha() {
  return Array.from({ length: 40 }, () => '0123456789abcdef'[Math.floor(Math.random() * 16)]).join('');
}

export function DemoWorkspaceProvider({ children }) {
  const [repos, setRepos] = useState(DEMO_REPOS);
  const [selectedRepoId, setSelectedRepoId] = useState(DEMO_REPOS[0].id);
  const [allApprovals, setAllApprovals] = useState(DEMO_APPROVALS);
  const [approvalFilter, setApprovalFilter] = useState('PENDING');
  const [notifications, setNotifications] = useState(() => DEMO_NOTIFICATIONS.map((n) => ({ ...n, read: false })));
  const timers = useRef(new Map());
  const reposRef = useRef(repos);

  useEffect(() => {
    reposRef.current = repos;
  }, [repos]);

  const patchRepo = useCallback((id, patch) => {
    setRepos((list) => list.map((r) => (r.id === id ? { ...r, ...(typeof patch === 'function' ? patch(r) : patch) } : r)));
  }, []);

  // Advances one simulated index job until it reaches 100%, the way polling /api/index-jobs/{id} would.
  const runJob = useCallback(
    (repoId) => {
      if (timers.current.has(repoId)) return;
      const id = setInterval(() => {
        const job = reposRef.current.find((r) => r.id === repoId)?.lastJob;
        if (!job || job.status !== 'RUNNING') {
          clearInterval(id);
          timers.current.delete(repoId);
          return;
        }
        const step = Math.ceil(job.totalFiles * (0.012 + Math.random() * 0.02));
        const processed = Math.min(job.totalFiles, job.processedFiles + step);
        const percent = Math.round((100 * processed) / job.totalFiles);
        const finished = processed >= job.totalFiles;
        const phase = percent < 18 ? PHASES[0] : percent < 92 ? PHASES[1] : PHASES[2];
        const next = {
          status: finished ? 'READY' : 'INDEXING',
          lastJob: {
            ...job,
            processedFiles: processed,
            progressPercent: percent,
            chunksCreated: Math.round(processed * 7.6),
            phase,
            status: finished ? 'DONE' : 'RUNNING',
            finishedAt: finished ? new Date().toISOString() : null,
          },
        };
        // Keep the ref in step immediately so the next tick never reads a stale job.
        reposRef.current = reposRef.current.map((r) => (r.id === repoId ? { ...r, ...next } : r));
        patchRepo(repoId, next);
        if (finished) {
          clearInterval(id);
          timers.current.delete(repoId);
        }
      }, TICK_MS);
      timers.current.set(repoId, id);
    },
    [patchRepo],
  );

  // Resume any job that was already running in the sample data.
  useEffect(() => {
    const map = timers.current;
    DEMO_REPOS.filter((r) => r.lastJob?.status === 'RUNNING').forEach((r) => runJob(r.id));
    return () => {
      map.forEach(clearInterval);
      map.clear();
    };
  }, [runJob]);

  const startIndexing = useCallback(
    async (target) => {
      const repoId = target.id;
      const repo = reposRef.current.find((r) => r.id === repoId);
      const incremental = repo?.status === 'READY';
      const totalFiles = incremental ? 6 + Math.floor(Math.random() * 18) : 120 + Math.floor(Math.random() * 260);
      const job = {
        id: Math.floor(Math.random() * 1000) + 100,
        status: 'RUNNING',
        phase: 'FETCHING',
        processedFiles: 0,
        totalFiles,
        progressPercent: 0,
        chunksCreated: 0,
        commitSha: randomSha(),
        errorMessage: null,
        mode: incremental ? 'INCREMENTAL' : 'FULL',
        triggerSource: 'MANUAL',
        removedFiles: 0,
        startedAt: new Date().toISOString(),
        finishedAt: null,
      };
      reposRef.current = reposRef.current.map((r) => (r.id === repoId ? { ...r, status: 'INDEXING', lastJob: job } : r));
      patchRepo(repoId, { status: 'INDEXING', lastJob: job });
      runJob(repoId);
      return { ok: true, job };
    },
    [patchRepo, runJob],
  );

  const connectRepo = useCallback(async (fullName, gitHubRepo = null) => {
    const list = reposRef.current;
    const repo = {
      id: Math.max(0, ...list.map((r) => r.id)) + 2,
      githubRepoId: gitHubRepo?.id ?? Math.floor(Math.random() * 1e6),
      fullName,
      defaultBranch: gitHubRepo?.defaultBranch || 'main',
      isPrivate: Boolean(gitHubRepo?.isPrivate),
      status: 'CONNECTED',
      createdAt: new Date().toISOString(),
      language: 'Java',
      lastJob: null,
    };
    reposRef.current = [repo, ...list];
    setRepos((current) => [repo, ...current]);
    return { ok: true, repo };
  }, []);

  const loadGitHubRepos = useCallback(async (page = 1) => (page === 1 ? DEMO_GITHUB_REPOS : []), []);

  const decideApproval = useCallback(
    async (id, decision) => {
      const current = allApprovals.find((a) => a.id === id);
      if (!current) return { ok: false, error: { code: 'APPROVAL_NOT_FOUND', message: 'This sample proposal no longer exists.' } };
      // demoDecision marks it as a browser-only decision: the UI never presents it as posted.
      const updated = { ...current, status: decision === 'APPROVE' ? 'APPROVED' : 'REJECTED', decidedAt: new Date().toISOString(), execution: null, demoDecision: true };
      setAllApprovals((list) => list.map((a) => (a.id === id ? updated : a)));
      return { ok: true, approval: updated, alreadyDecided: false };
    },
    [allApprovals],
  );

  const markNotificationsRead = useCallback(() => setNotifications((list) => list.map((n) => ({ ...n, read: true }))), []);
  const noop = useCallback(async () => {}, []);

  const selectedRepo = repos.find((r) => r.id === selectedRepoId) ?? repos[0] ?? null;
  const approvalCounts = useMemo(() => {
    const counts = { ALL: allApprovals.length };
    ALL_STATUSES.forEach((s) => {
      counts[s] = allApprovals.filter((a) => a.status === s).length;
    });
    return counts;
  }, [allApprovals]);
  const approvals = useMemo(
    () => allApprovals.filter((a) => approvalFilter === 'ALL' || a.status === approvalFilter),
    [allApprovals, approvalFilter],
  );
  const indexingRepoIds = useMemo(() => new Set(), []);

  /** Simulated disconnect (demo data only, nothing is sent). */
  const disconnectRepo = useCallback(async (target) => {
    reposRef.current = reposRef.current.filter((r) => r.id !== target.id);
    setRepos((current) => current.filter((r) => r.id !== target.id));
    return { ok: true };
  }, []);

  const value = useMemo(
    () => ({
      isLive: false,
      repos,
      reposStatus: 'ready',
      reposError: null,
      reloadRepos: noop,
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
      approvalsStatus: 'ready',
      approvalsError: null,
      reloadApprovals: noop,
      refreshApproval: noop,
      approvalCounts,
      pendingApprovals: approvalCounts.PENDING,
      decideApproval,
      notifications,
      notificationsAvailable: true,
      markNotificationsRead,
    }),
    [repos, noop, selectedRepo, indexingRepoIds, startIndexing, connectRepo, disconnectRepo, loadGitHubRepos, approvals, approvalFilter, approvalCounts, decideApproval, notifications, markNotificationsRead],
  );

  return <WorkspaceContext.Provider value={value}>{children}</WorkspaceContext.Provider>;
}

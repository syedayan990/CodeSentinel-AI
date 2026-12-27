import { useCallback, useEffect, useMemo, useState } from 'react';
import { Check, Globe, Lock, Search } from 'lucide-react';
import { Modal } from '../ui/Modal';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Indicators';
import { InlineError, LoadState } from '../ui/LoadState';
import { REPO_FULL_NAME, getGitHubAccess } from '../../services/codesentinelApi';
import { useWorkspace } from '../../context/WorkspaceContext';
import { OAUTH_START_URL } from '../../lib/links';

/* Same GitHub sign-in, additionally asking for the "repo" scope (backend allowlist: GitHubScopeUpgradeResolver). */
const PRIVATE_ACCESS_URL = `${OAUTH_START_URL}?scope_upgrade=repo`;

/** Lower-cases an optional string; anything else (missing name, null) becomes ''. */
const lower = (s) => (typeof s === 'string' ? s.toLowerCase() : '');

/**
 * Pick a repository from your GitHub account (GET /api/github/repos, read on the server with your
 * stored GitHub token) or type owner/name, then POST /api/repos. In demo mode the list is sample data
 * and connecting only adds a row in this tab.
 */
export function ConnectRepoModal({ open, onClose, onConnected }) {
  const { isLive, repos, connectRepo, loadGitHubRepos } = useWorkspace();
  const [query, setQuery] = useState('');
  const [manual, setManual] = useState('');
  const [picked, setPicked] = useState(null);
  const [list, setList] = useState({ items: [], page: 0, status: 'idle', error: null, more: true });
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState(null);
  const connected = useMemo(() => new Set(repos.map((r) => lower(r.fullName))), [repos]);

  const loadPage = useCallback(
    async (page, signal) => {
      setList((l) => ({ ...l, status: 'loading', error: null }));
      try {
        const items = await loadGitHubRepos(page, { signal });
        const batch = Array.isArray(items) ? items : [];
        setList((l) => ({
          items: page === 1 ? batch : [...l.items, ...batch.filter((r) => !l.items.some((x) => x.id === r.id))],
          page,
          status: 'ready',
          error: null,
          more: batch.length > 0,
        }));
      } catch (error) {
        if (error?.name === 'AbortError') return;
        setList((l) => ({ ...l, status: 'error', error: { code: error?.code, message: error?.message, retryAfterSeconds: error?.retryAfterSeconds ?? null } }));
      }
    },
    [loadGitHubRepos],
  );

  useEffect(() => {
    if (!open) return undefined;
    const controller = new AbortController();
    // Read the account's repositories each time the dialog opens.
    loadPage(1, controller.signal);
    return () => controller.abort();
  }, [open, loadPage]);

  // Live only: does the list include private repositories (GitHub "repo" scope granted)? null = unknown.
  const [privateAccess, setPrivateAccess] = useState(null);
  useEffect(() => {
    if (!open || !isLive) return undefined;
    const controller = new AbortController();
    getGitHubAccess({ signal: controller.signal })
      .then((a) => setPrivateAccess(Boolean(a?.privateRepositories)))
      .catch(() => setPrivateAccess(null)); // the note is informational; the list itself reports real errors
    return () => controller.abort();
  }, [open, isLive]);

  const needle = query.trim().toLowerCase();
  const matches = list.items.filter((r) => lower(r.fullName).includes(needle));
  const manualValue = manual.trim();
  const manualValid = REPO_FULL_NAME.test(manualValue);
  const manualTaken = manualValid && connected.has(manualValue.toLowerCase());
  const target = picked ?? (manualValid && !manualTaken ? { fullName: manualValue } : null);

  const close = () => {
    if (submitting) return;
    setQuery('');
    setManual('');
    setPicked(null);
    setSubmitError(null);
    onClose();
  };

  const submit = async () => {
    if (!target || submitting) return;
    setSubmitting(true);
    setSubmitError(null);
    const result = await connectRepo(target.fullName, picked);
    setSubmitting(false);
    if (!result.ok) {
      if (result.error) setSubmitError(result.error);
      return;
    }
    onConnected(result.repo);
    setQuery('');
    setManual('');
    setPicked(null);
    onClose();
  };

  return (
    <Modal
      open={open}
      onClose={close}
      width={560}
      title="Connect a repository"
      description="CodeSentinel reads the repositories your GitHub sign-in can access. Connecting does not index it yet."
      footer={
        <>
          <span className="mr-auto self-center text-xs text-ink-3">
            {isLive ? 'Saved to your CodeSentinel account. Nothing is written to GitHub.' : 'Sample list. Connecting adds it to this demo only.'}
          </span>
          <Button onClick={close} disabled={submitting}>
            Cancel
          </Button>
          <Button variant="primary" onClick={submit} disabled={!target} loading={submitting}>
            Connect{target ? ` ${target.fullName.split('/')[1]}` : ''}
          </Button>
        </>
      }
    >
      <div className="input-group mb-3">
        <Search size={14} />
        <input className="input" placeholder="Filter your GitHub repositories" value={query} onChange={(e) => setQuery(e.target.value)} aria-label="Filter repositories" />
      </div>

      <div className="border border-line rounded-lg max-h-[264px] overflow-y-auto" role="listbox" aria-label="Your GitHub repositories" aria-busy={list.status === 'loading'}>
        {list.status === 'loading' && list.items.length === 0 && <LoadState status="loading" what="your GitHub repositories" rows={4} />}
        {list.status === 'error' && list.items.length === 0 && (
          <LoadState status="error" error={list.error} onRetry={() => loadPage(1)} what="your GitHub repositories" />
        )}
        {list.status === 'ready' && list.items.length === 0 && (
          <p className="p-5 text-center text-ink-3 text-[13px]">Your GitHub sign-in can't see any repositories. You can still enter one below.</p>
        )}
        {list.items.length > 0 && matches.length === 0 && <p className="p-5 text-center text-ink-3 text-[13px]">No repositories match “{query}”.</p>}
        {matches.map((r) => {
          const isConnected = connected.has(lower(r.fullName));
          const isPicked = picked?.id === r.id;
          return (
            <button
              key={r.id}
              type="button"
              role="option"
              aria-selected={isPicked}
              disabled={isConnected}
              onClick={() => {
                setPicked(isPicked ? null : r);
                setManual('');
                setSubmitError(null);
              }}
              className={`w-full flex items-center gap-3 px-3.5 py-2.5 text-left border-b border-[var(--line-faint)] last:border-0 transition-colors ${
                isPicked ? 'bg-[var(--accent-soft)]' : 'hover:bg-white/[0.03]'
              } disabled:opacity-50`}
            >
              {r.isPrivate ? <Lock size={14} className="text-ink-3 flex-none" /> : <Globe size={14} className="text-ink-3 flex-none" />}
              <span className="min-w-0 flex-1">
                <span className="block mono text-[13px] truncate">{r.fullName}</span>
                {r.description && <span className="block text-xs text-ink-3 truncate mt-0.5">{r.description}</span>}
              </span>
              {isConnected ? <Badge>Connected</Badge> : isPicked ? <Check size={16} className="text-accent" /> : null}
            </button>
          );
        })}
        {isLive && list.items.length > 0 && list.more && (
          <div className="p-2 text-center">
            <Button variant="ghost" size="sm" onClick={() => loadPage(list.page + 1)} loading={list.status === 'loading'}>
              Load more
            </Button>
          </div>
        )}
        {list.status === 'error' && list.items.length > 0 && <InlineError error={list.error} onRetry={() => loadPage(list.page + 1)} className="m-2" />}
      </div>

      {isLive && privateAccess === false && (
        <p className="mt-2 text-xs text-ink-3 leading-relaxed">
          Showing public repositories only.{' '}
          <a href={PRIVATE_ACCESS_URL}>
            Include private repositories
          </a>{' '}
          signs you in with GitHub again and asks for its <code className="mono">repo</code> permission. GitHub has no read-only option for
          private repositories, so that permission also allows writing; CodeSentinel still posts nothing without your approval.
        </p>
      )}
      {isLive && privateAccess === true && (
        <p className="mt-2 text-xs text-ink-3">Includes the private repositories your GitHub account can access.</p>
      )}

      <div className="field mt-4">
        <label htmlFor="manual-repo" className="field-label">
          Or enter it directly
        </label>
        <input
          id="manual-repo"
          className="input mono"
          placeholder="owner/repository"
          value={manual}
          aria-invalid={manual.length > 0 && (!manualValid || manualTaken)}
          onChange={(e) => {
            setManual(e.target.value);
            setPicked(null);
            setSubmitError(null);
          }}
        />
        {manual && !manualValid && <span className="field-error">Use the form owner/repository (letters, digits, “.”, “_” and “-”).</span>}
        {manualTaken && <span className="field-error">That repository is already connected.</span>}
      </div>

      {submitError && (
        <InlineError
          className="mt-4"
          error={{
            ...submitError,
            message: submitError.fieldErrors ? Object.values(submitError.fieldErrors).join(' ') || submitError.message : submitError.message,
          }}
        />
      )}
    </Modal>
  );
}

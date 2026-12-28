import { useRef, useState } from 'react';
import { FolderGit2, Plus, Search } from 'lucide-react';
import { useWorkspace } from '../context/WorkspaceContext';
import { useToast } from '../context/ToastContext';
import { RepoRow } from '../components/repos/RepoRow';
import { ConnectRepoModal } from '../components/repos/ConnectRepoModal';
import { DisconnectRepoModal } from '../components/repos/DisconnectRepoModal';
import { Button } from '../components/ui/Button';
import { Badge, DemoFlag, EmptyState } from '../components/ui/Indicators';
import { InlineError, LoadState } from '../components/ui/LoadState';
import { Segmented } from '../components/ui/SlidingTabs';
import { slashKey, useHotkey } from '../hooks/useHotkey';

const STATUS_FILTERS = [
  { value: 'ALL', label: 'All' },
  { value: 'READY', label: 'Ready' },
  { value: 'INDEXING', label: 'Indexing' },
  { value: 'ATTENTION', label: 'Needs attention' },
];

const VISIBILITY = [
  { value: 'ALL', label: 'Any visibility' },
  { value: 'PRIVATE', label: 'Private' },
  { value: 'PUBLIC', label: 'Public' },
];

/** " Try again in 45 min." from Retry-After seconds; nothing when unknown (never "0 s"). */
function retryHint(seconds) {
  if (!Number.isFinite(seconds) || seconds <= 0) return '';
  if (seconds < 120) return ` Try again in ${Math.ceil(seconds)} s.`;
  if (seconds < 7200) return ` Try again in ${Math.ceil(seconds / 60)} min.`;
  return ` Try again in ${Math.ceil(seconds / 3600)} h.`;
}

export default function RepositoriesPage() {
  const { isLive, repos, reposStatus, reposError, reloadRepos, startIndexing, indexingRepoIds, disconnectRepo } = useWorkspace();
  const { notify } = useToast();
  const [query, setQuery] = useState('');
  const [status, setStatus] = useState('ALL');
  const [visibility, setVisibility] = useState('ALL');
  const [connectOpen, setConnectOpen] = useState(false);
  const [disconnecting, setDisconnecting] = useState(null); // Phase K: the repository in the confirm modal
  const searchRef = useRef(null);
  // Phase M: "/" jumps to the search box (ignored while typing in another field)
  useHotkey(slashKey, (event) => {
    event.preventDefault();
    searchRef.current?.focus();
  });

  const q = query.trim().toLowerCase();
  const filtered = repos.filter((r) => {
    if (q && !r.fullName.toLowerCase().includes(q)) return false;
    if (status === 'ATTENTION' && !['FAILED', 'CONNECTED'].includes(r.status)) return false;
    if (status !== 'ALL' && status !== 'ATTENTION' && r.status !== status) return false;
    if (visibility === 'PRIVATE' && !r.isPrivate) return false;
    if (visibility === 'PUBLIC' && r.isPrivate) return false;
    return true;
  });

  const index = async (repo) => {
    const name = repo.fullName.split('/')[1];
    const result = await startIndexing(repo);
    if (result.ok) {
      notify({
        tone: 'info',
        title: repo.status === 'READY' ? `Re-indexing ${name}` : `Indexing ${name}`,
        body: isLive
          ? 'Queued on CodeSentinel. Progress shows here while this tab is open.'
          : 'Simulated in this browser. Nothing was sent to CodeSentinel.',
      });
    } else if (result.error) {
      // Phase J: 429 RATE_LIMITED (hourly re-index limit) and INDEX_BUDGET_EXCEEDED carry Retry-After
      notify({ tone: 'error', title: `Couldn't index ${name}`, body: `${result.error.message}${retryHint(result.error.retryAfterSeconds)}` });
    }
  };

  const filtersActive = q || status !== 'ALL' || visibility !== 'ALL';

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">Repositories</h1>
          <p className="page-lede">Your repositories and how up to date each index is.</p>
        </div>
        <div className="flex items-center gap-3">
          {isLive ? (
            <Badge tone="ok" dot title="Read from the CodeSentinel API">
              Live
            </Badge>
          ) : (
            <DemoFlag />
          )}
          <Button variant="primary" onClick={() => setConnectOpen(true)}>
            <Plus size={15} /> Connect repository
          </Button>
        </div>
      </div>

      <div className="flex flex-wrap items-center gap-3 mb-4">
        <div className="input-group flex-1 min-w-[220px] max-w-[360px]">
          <Search size={14} />
          <input
            ref={searchRef}
            className="input"
            placeholder="Search by owner or name"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            aria-label="Search repositories"
            aria-keyshortcuts="/"
          />
        </div>
        <Segmented label="Filter by status" options={STATUS_FILTERS} value={status} onChange={setStatus} />
        <select className="select w-auto" value={visibility} onChange={(e) => setVisibility(e.target.value)} aria-label="Filter by visibility">
          {VISIBILITY.map((v) => (
            <option key={v.value} value={v.value}>
              {v.label}
            </option>
          ))}
        </select>
      </div>

      {reposError && reposStatus === 'ready' && <InlineError error={reposError} onRetry={reloadRepos} className="mb-4" />}

      <section className="panel panel--plain" aria-label="Connected repositories">
        {reposStatus !== 'ready' ? (
          <LoadState status={reposStatus} error={reposError} onRetry={reloadRepos} what="your repositories" />
        ) : repos.length === 0 ? (
          <EmptyState icon={FolderGit2} title="No repositories yet" action={<Button variant="primary" onClick={() => setConnectOpen(true)}>Connect your first repository</Button>}>
            Connect a repository from your GitHub account, then index it to make it searchable.
          </EmptyState>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon={Search}
            title="No repositories match"
            action={
              <Button
                onClick={() => {
                  setQuery('');
                  setStatus('ALL');
                  setVisibility('ALL');
                }}
              >
                Clear filters
              </Button>
            }
          >
            Nothing matches the current search and filters.
          </EmptyState>
        ) : (
          <div>
            {filtered.map((repo) => (
              <div key={repo.id}>
                <RepoRow repo={repo} onIndex={index} onDisconnect={setDisconnecting} requesting={indexingRepoIds.has(repo.id)} />
              </div>
            ))}
          </div>
        )}
      </section>
      {filtersActive && filtered.length > 0 && (
        <p className="mt-3 text-xs text-ink-3">
          Showing {filtered.length} of {repos.length}
        </p>
      )}

      <DisconnectRepoModal
        repo={disconnecting}
        isLive={isLive}
        onDisconnect={disconnectRepo}
        onClose={(done) => {
          setDisconnecting(null);
          if (done) notify({ tone: 'success', title: `${done.fullName} disconnected`, body: 'Its index was deleted. You can connect it again at any time.' });
        }}
      />

      <ConnectRepoModal
        open={connectOpen}
        onClose={() => setConnectOpen(false)}
        onConnected={(repo) =>
          notify({
            tone: 'success',
            title: `${repo.fullName} connected`,
            body: isLive ? 'Connected to your CodeSentinel account. Index it to start asking questions.' : 'Added to this demo workspace. Index it to start asking questions.',
          })
        }
      />
    </div>
  );
}

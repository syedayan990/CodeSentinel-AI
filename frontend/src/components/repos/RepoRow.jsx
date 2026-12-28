import { useNavigate } from 'react-router-dom';
import { Copy, ExternalLink, GitBranch, GitCommitHorizontal, Globe, Lock, MessageSquareCode, MoreHorizontal, RefreshCw, Unplug, Webhook } from 'lucide-react';
import { useWorkspace } from '../../context/WorkspaceContext';
import { useToast } from '../../context/ToastContext';
import { Button } from '../ui/Button';
import { CommitSha } from '../ui/CommitSha';
import { Badge, Progress } from '../ui/Indicators';
import { Popover } from '../ui/Popover';
import { HoverCard } from '../ui/Tooltip';
import { dateTime, formatNumber, splitRepo, timeAgo } from '../../lib/format';

export const REPO_STATUS = {
  READY: { tone: 'ok', label: 'Ready' },
  INDEXING: { tone: 'info', label: 'Indexing' },
  CONNECTED: { tone: undefined, label: 'Not indexed' },
  FAILED: { tone: 'danger', label: 'Failed' },
};

const PHASE_LABEL = { FETCHING: 'Fetching files', EMBEDDING: 'Indexing code sections', SAVING: 'Saving' };

// Shown when the API cannot say more: RepoResponse has no latest job, and job ids live in this tab only.
const NO_JOB_LOOKUP = "CodeSentinel has no endpoint for a repository's latest index job, so details are only shown for jobs started in this tab.";

function IndexInfo({ repo, isLive }) {
  const job = repo.lastJob;
  if (repo.status === 'INDEXING' && job) {
    return (
      <div className="min-w-0">
        <div className="flex justify-between text-xs mb-1.5">
          <span className="text-ink-2">{job.status === 'QUEUED' ? 'Queued' : (PHASE_LABEL[job.phase] ?? 'Working')}</span>
          {job.totalFiles > 0 && (
            <span className="text-ink-3 tabular">
              {job.processedFiles} of {job.totalFiles} files
            </span>
          )}
        </div>
        <Progress value={job.progressPercent} indeterminate={job.status === 'QUEUED'} label={`Indexing ${repo.fullName}`} />
        {repo.jobError && <p className="text-[11.5px] text-warn mt-1">Progress update failed: {repo.jobError.message}</p>}
      </div>
    );
  }
  if (repo.status === 'INDEXING') {
    return (
      <div className="min-w-0" title={NO_JOB_LOOKUP}>
        <div className="text-xs text-ink-2 mb-1.5">Indexing, progress unknown</div>
        <Progress indeterminate label={`Indexing ${repo.fullName}`} />
      </div>
    );
  }
  if (repo.status === 'FAILED') {
    return job ? (
      <p className="text-xs text-[#f2a0a6] leading-snug line-clamp-2">{job.errorMessage || 'Indexing failed.'}</p>
    ) : (
      <span className="text-xs text-[#f2a0a6]" title={NO_JOB_LOOKUP}>
        Last indexing failed (no details)
      </span>
    );
  }
  if (!job) {
    if (!isLive) return <span className="text-xs text-ink-3">Never indexed</span>;
    return repo.status === 'READY' ? (
      <span className="text-xs text-ink-3" title={NO_JOB_LOOKUP}>
        Indexed (no commit info)
      </span>
    ) : (
      <span className="text-xs text-ink-3">Not indexed yet</span>
    );
  }
  if (job.status === 'FAILED') {
    // Phase J: a failed RE-index leaves the previous index in use, and the repository stays READY
    return (
      <div className="text-xs leading-snug min-w-0" role="status">
        <p className="text-warn line-clamp-2">Last re-index failed: {job.errorMessage || 'unknown reason'}</p>
        <p className="text-ink-3 mt-0.5">The previous index is still used for answers.</p>
      </div>
    );
  }
  const reused = count(job.chunksReused);
  const embedded = count(job.chunksEmbedded);
  // A chunk is a section of code; "reused" ones kept their embedding from the previous index, "embedded" ones were new or changed
  const reuseCard = (
    <>
      <span className="block">
        {formatNumber(embedded)} new or changed {embedded === 1 ? 'code section was' : 'code sections were'} embedded.
      </span>
      <span className="block mt-1">
        {formatNumber(reused)} of {formatNumber(reused + embedded)} {reused + embedded === 1 ? 'was' : 'were'} reused from the previous index.
      </span>
      <span className="block text-ink-3 mt-1">Only embedding new or changed code uses tokens.</span>
    </>
  );
  return (
    <div className="text-xs text-ink-3 leading-relaxed">
      <div className="flex items-center gap-1.5">
        <GitCommitHorizontal size={13} aria-hidden="true" />
        <CommitSha sha={job.commitSha} at={job.finishedAt} className="text-ink-2" />
        <span>indexed {timeAgo(job.finishedAt)}</span>
      </div>
      <div className="flex items-center gap-1.5 mt-0.5">
        {job.triggerSource === 'WEBHOOK' ? <Webhook size={12} aria-hidden="true" /> : <RefreshCw size={12} aria-hidden="true" />}
        {job.mode === 'INCREMENTAL' ? 'Incremental' : 'Full'}, {formatNumber(job.chunksCreated)} code sections
      </div>
      {reused + embedded > 0 && (
        <HoverCard content={reuseCard}>
          <div className="mt-0.5 tabular w-fit" tabIndex={0}>
            {formatNumber(embedded)} new, {formatNumber(reused)} reused
          </div>
        </HoverCard>
      )}
      <FileLimitNote job={job} />
    </div>
  );
}

const count = (n) => (Number.isFinite(n) && n > 0 ? n : 0);

/**
 * IndexJobResponse.limitReached / skippedFiles / skippedSample: eligible files left out because app.indexing.max-files
 * was reached (Phase J: with up to 50 of their paths), and skippedBinary: files whose bytes were binary.
 */
function FileLimitNote({ job }) {
  const skipped = count(job?.skippedFiles);
  const binary = count(job?.skippedBinary);
  if (!job?.limitReached && binary === 0) return null;
  const planned = count(job.totalFiles);
  const sample = Array.isArray(job.skippedSample) ? job.skippedSample : [];
  return (
    <div className="text-[11.5px] text-warn mt-1 leading-snug" role="status">
      {job.limitReached && (
        <p>
          Indexed {formatNumber(planned - binary)} of {formatNumber(planned + skipped)} files.{' '}
          {formatNumber(skipped)} {skipped === 1 ? 'file was' : 'files were'} skipped (file limit).
        </p>
      )}
      {binary > 0 && (
        <p>
          {formatNumber(binary)} binary {binary === 1 ? 'file was' : 'files were'} skipped.
        </p>
      )}
      {job.limitReached && sample.length > 0 && (
        <details className="mt-0.5 text-ink-3">
          <summary className="cursor-pointer">Show skipped files</summary>
          <ul className="mono mt-1 max-h-40 overflow-auto">
            {sample.map((p) => (
              <li key={p} className="truncate" title={p}>
                {p}
              </li>
            ))}
          </ul>
          {skipped > sample.length && <p>…and {formatNumber(skipped - sample.length)} more</p>}
        </details>
      )}
    </div>
  );
}

export function RepoRow({ repo, onIndex, onDisconnect, requesting = false }) {
  const { setSelectedRepoId, isLive } = useWorkspace();
  const { notify } = useToast();
  const navigate = useNavigate();
  const { owner, name } = splitRepo(repo.fullName);
  const sha = repo.lastJob?.commitSha;
  const copySha = async () => {
    try {
      await navigator.clipboard.writeText(sha);
      notify({ tone: 'success', title: 'Commit SHA copied' });
    } catch {
      notify({ tone: 'error', title: "Couldn't copy the SHA", body: 'Your browser blocked the clipboard.' });
    }
  };
  const details = (
    <>
      <span className="block text-ink">{repo.fullName}</span>
      <span className="block text-ink-3 mt-1">
        {repo.isPrivate ? 'Private' : 'Public'}, default branch {repo.defaultBranch}
        {repo.language ? `, ${repo.language}` : ''}
      </span>
      {repo.lastJob?.finishedAt && <span className="block text-ink-3 mt-1">Last indexed {dateTime(repo.lastJob.finishedAt)}</span>}
      {repo.createdAt && <span className="block text-ink-3 mt-1">Connected {dateTime(repo.createdAt)}</span>}
    </>
  );
  const status = REPO_STATUS[repo.status] ?? { tone: undefined, label: repo.status };
  const busy = repo.status === 'INDEXING' || requesting;

  return (
    <div className="repo-row">
      <div className="min-w-0">
        <HoverCard content={details}>
          <div className="repo-name w-fit max-w-full" tabIndex={0}>
            {owner}/<b>{name}</b>
          </div>
        </HoverCard>
        <div className="repo-meta">
          <span>
            {repo.isPrivate ? <Lock size={12} aria-hidden="true" /> : <Globe size={12} aria-hidden="true" />}
            {repo.isPrivate ? 'Private' : 'Public'}
          </span>
          <span>
            <GitBranch size={12} aria-hidden="true" />
            <span>{repo.defaultBranch}</span>
          </span>
          {repo.language && <span>{repo.language}</span>}
        </div>
      </div>
      <div>
        <Badge tone={status.tone} dot>
          {status.label}
        </Badge>
      </div>
      <IndexInfo repo={repo} isLive={isLive} />
      <div className="flex items-center gap-1.5 justify-end">
        {repo.status === 'READY' && (
          <Button
            variant="ghost"
            size="sm"
            onClick={() => {
              setSelectedRepoId(repo.id);
              navigate('/chat');
            }}
          >
            <MessageSquareCode size={14} /> Ask
          </Button>
        )}
        <Button size="sm" onClick={() => onIndex(repo)} disabled={busy}>
          <RefreshCw size={13} className={busy ? 'spinner' : ''} />
          {repo.status === 'READY' ? 'Re-index' : repo.status === 'INDEXING' ? 'Indexing' : repo.status === 'FAILED' ? 'Retry' : 'Index'}
        </Button>
        {/* Phase M: the rarer actions live in a menu; visible on hover or focus, always visible on touch and narrow screens */}
        <Popover
          label={`Actions for ${repo.fullName}`}
          renderTrigger={(props, open) => (
            <Button {...props} variant="ghost" size="sm" icon className={`row-more${open ? ' is-open' : ''}`} aria-label={`More actions for ${repo.fullName}`}>
              <MoreHorizontal size={15} />
            </Button>
          )}
        >
          {(close) => (
            <>
              {sha && (
                <button type="button" role="menuitem" className="menu-item" onClick={() => { close(); copySha(); }}>
                  <Copy size={14} aria-hidden="true" /> Copy commit SHA
                </button>
              )}
              <a role="menuitem" className="menu-item" href={`https://github.com/${repo.fullName}`} target="_blank" rel="noreferrer" onClick={close}>
                <ExternalLink size={14} aria-hidden="true" /> Open on GitHub
              </a>
              {onDisconnect && (
                <button
                  type="button"
                  role="menuitem"
                  className="menu-item menu-item--danger"
                  disabled={busy}
                  title={busy ? 'Wait until indexing finishes to disconnect' : undefined}
                  aria-label={`Disconnect ${repo.fullName}`}
                  onClick={() => { close(); onDisconnect(repo); }}
                >
                  <Unplug size={14} aria-hidden="true" /> Disconnect…
                </button>
              )}
            </>
          )}
        </Popover>
      </div>
    </div>
  );
}

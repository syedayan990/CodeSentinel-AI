import { useNavigate } from 'react-router-dom';
import { GitBranch, GitCommitHorizontal, Globe, Lock, MessageSquareCode, RefreshCw, Unplug, Webhook } from 'lucide-react';
import { useWorkspace } from '../../context/WorkspaceContext';
import { Button } from '../ui/Button';
import { Badge, Progress } from '../ui/Indicators';
import { formatNumber, shortSha, splitRepo, timeAgo } from '../../lib/format';

export const REPO_STATUS = {
  READY: { tone: 'ok', label: 'Ready' },
  INDEXING: { tone: 'info', label: 'Indexing' },
  CONNECTED: { tone: undefined, label: 'Not indexed' },
  FAILED: { tone: 'danger', label: 'Failed' },
};

const PHASE_LABEL = { FETCHING: 'Fetching files', EMBEDDING: 'Embedding chunks', SAVING: 'Saving' };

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
            <span className="mono text-ink-3 tabular">
              {job.processedFiles}/{job.totalFiles} files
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
        <div className="text-xs text-ink-2 mb-1.5">Indexing · progress not available here</div>
        <Progress indeterminate label={`Indexing ${repo.fullName}`} />
      </div>
    );
  }
  if (repo.status === 'FAILED') {
    return job ? (
      <p className="text-xs text-[#f2a0a6] leading-snug line-clamp-2">{job.errorMessage || 'Indexing failed.'}</p>
    ) : (
      <span className="text-xs text-[#f2a0a6]" title={NO_JOB_LOOKUP}>
        Last indexing failed · details unavailable
      </span>
    );
  }
  if (!job) {
    if (!isLive) return <span className="text-xs text-ink-3">Never indexed</span>;
    return repo.status === 'READY' ? (
      <span className="text-xs text-ink-3" title={NO_JOB_LOOKUP}>
        Indexed · commit and date unavailable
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
  return (
    <div className="text-xs text-ink-3 leading-relaxed">
      <div className="flex items-center gap-1.5">
        <GitCommitHorizontal size={13} aria-hidden="true" />
        <span className="mono text-ink-2">{job.commitSha ? shortSha(job.commitSha) : 'commit unknown'}</span>
        <span>· {timeAgo(job.finishedAt)}</span>
      </div>
      <div className="flex items-center gap-1.5 mt-0.5">
        {job.triggerSource === 'WEBHOOK' ? <Webhook size={12} aria-hidden="true" /> : <RefreshCw size={12} aria-hidden="true" />}
        {job.mode === 'INCREMENTAL' ? 'Incremental' : 'Full'}, {formatNumber(job.chunksCreated)} chunks
      </div>
      {reused + embedded > 0 && (
        <div className="mt-0.5 tabular">
          {formatNumber(reused)} reused · {formatNumber(embedded)} embedded
        </div>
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
  const navigate = useNavigate();
  const { owner, name } = splitRepo(repo.fullName);
  const status = REPO_STATUS[repo.status] ?? { tone: undefined, label: repo.status };
  const busy = repo.status === 'INDEXING' || requesting;

  return (
    <div className="repo-row">
      <div className="min-w-0">
        <div className="repo-name">
          {owner}/<b>{name}</b>
        </div>
        <div className="repo-meta">
          <span>
            {repo.isPrivate ? <Lock size={12} aria-hidden="true" /> : <Globe size={12} aria-hidden="true" />}
            {repo.isPrivate ? 'Private' : 'Public'}
          </span>
          <span>
            <GitBranch size={12} aria-hidden="true" />
            <span className="mono">{repo.defaultBranch}</span>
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
        {onDisconnect && (
          <Button
            variant="ghost"
            size="sm"
            icon
            onClick={() => onDisconnect(repo)}
            disabled={busy}
            aria-label={`Disconnect ${repo.fullName}`}
            title={busy ? 'Wait until indexing finishes to disconnect' : 'Disconnect from CodeSentinel'}
          >
            <Unplug size={14} />
          </Button>
        )}
        <Button size="sm" onClick={() => onIndex(repo)} disabled={busy}>
          <RefreshCw size={13} className={busy ? 'spinner' : ''} />
          {repo.status === 'READY' ? 'Re-index' : repo.status === 'INDEXING' ? 'Indexing' : repo.status === 'FAILED' ? 'Retry' : 'Index'}
        </Button>
      </div>
    </div>
  );
}

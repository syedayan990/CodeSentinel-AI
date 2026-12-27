import { useNavigate } from 'react-router-dom';
import { GitBranch, GitCommitHorizontal, Globe, Lock, MessageSquareCode, RefreshCw, Webhook } from 'lucide-react';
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
      <FileLimitNote job={job} />
    </div>
  );
}

/** IndexJobResponse.limitReached / skippedFiles: eligible files left out because app.indexing.max-files was reached. */
function FileLimitNote({ job }) {
  if (!job?.limitReached) return null;
  const n = Number.isFinite(job.skippedFiles) ? job.skippedFiles : 0;
  return (
    <p className="text-[11.5px] text-warn mt-1 leading-snug" role="status">
      {formatNumber(n)} {n === 1 ? 'file was' : 'files were'} not indexed because the file limit was reached
    </p>
  );
}

export function RepoRow({ repo, onIndex, requesting = false }) {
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
        <Button size="sm" onClick={() => onIndex(repo)} disabled={busy}>
          <RefreshCw size={13} className={busy ? 'spinner' : ''} />
          {repo.status === 'READY' ? 'Re-index' : repo.status === 'INDEXING' ? 'Indexing' : repo.status === 'FAILED' ? 'Retry' : 'Index'}
        </Button>
      </div>
    </div>
  );
}

import { useId } from 'react';
import { useWorkspace } from '../../context/WorkspaceContext';

const STATUS_SUFFIX = { INDEXING: ' (indexing)', CONNECTED: ' (not indexed)', FAILED: ' (index failed)' };

/** Repository picker. Only READY repositories can be chatted with or reviewed, like the backend enforces. */
export function RepoSelect({ label = 'Repository', hideLabel = false, className = '' }) {
  const { repos, selectedRepo, setSelectedRepoId } = useWorkspace();
  const id = useId();
  return (
    <div className={`field ${className}`}>
      <label htmlFor={id} className={hideLabel ? 'sr-only' : 'field-label'}>
        {label}
      </label>
      <select id={id} className="select mono text-[13px]" value={selectedRepo?.id ?? ''} onChange={(e) => setSelectedRepoId(Number(e.target.value))} disabled={!repos.length}>
        {!repos.length && <option value="">No connected repositories</option>}
        {repos.map((r) => (
          <option key={r.id} value={r.id} disabled={r.status !== 'READY'}>
            {r.fullName}
            {STATUS_SUFFIX[r.status] ?? ''}
          </option>
        ))}
      </select>
    </div>
  );
}

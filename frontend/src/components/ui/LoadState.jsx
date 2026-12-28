import { CircleAlert, RotateCcw, WifiOff } from 'lucide-react';
import { Button } from './Button';
import { EmptyState, Skeleton } from './Indicators';
import { GitHubAppInstallLink } from '../repos/GitHubAppInstallLink';

/**
 * Loading and failure states for data read from the CodeSentinel API, in the same visual language
 * as EmptyState. Renders nothing once the data is ready. There is deliberately no fallback to sample
 * data: a failure says what failed and offers a retry.
 */
export function LoadState({ status, error, onRetry, what = 'this data', rows = 3 }) {
  if (status === 'loading') {
    return (
      <div className="flex flex-col gap-3 p-5" role="status" aria-label={`Loading ${what}`}>
        {Array.from({ length: rows }, (_, i) => (
          <div key={i} className="flex items-center gap-4">
            <Skeleton width="38%" height={12} />
            <Skeleton width="18%" height={12} />
            <Skeleton width="24%" height={12} style={{ marginLeft: 'auto' }} />
          </div>
        ))}
      </div>
    );
  }
  if (status === 'error') return <ErrorState error={error} onRetry={onRetry} what={what} />;
  return null;
}

export function ErrorState({ error, onRetry, what = 'this data' }) {
  const offline = error?.code === 'NETWORK_ERROR';
  return (
    <div role="alert">
      <EmptyState
        icon={offline ? WifiOff : CircleAlert}
        title={offline ? 'CodeSentinel is not reachable' : `Couldn't load ${what}`}
        action={
          onRetry ? (
            <Button size="sm" onClick={() => onRetry()}>
              <RotateCcw size={13} /> Try again
            </Button>
          ) : null
        }
      >
        {error?.message}
        {error?.retryAfterSeconds != null ? ` Try again in ${error.retryAfterSeconds} s.` : ''}
        {error?.code && !offline ? <span className="block mono text-[11.5px] mt-1.5 opacity-80">{error.code}</span> : null}
      </EmptyState>
    </div>
  );
}

/** A one-line, inline version for errors beside data that is still shown. */
export function InlineError({ error, onRetry, className = '' }) {
  if (!error) return null;
  return (
    <div className={`gate text-[13px] items-center ${className}`} role="alert">
      <CircleAlert size={16} className="text-danger flex-none" />
      <span className="flex-1 min-w-0 text-ink-2">
        {error.message}
        {error.retryAfterSeconds != null ? ` Try again in ${error.retryAfterSeconds} s.` : ''}
        {error.code ? <span className="mono text-ink-3"> ({error.code})</span> : null}
        {error.code === 'GITHUB_APP_NOT_INSTALLED' ? <GitHubAppInstallLink className="ml-2" /> : null}
      </span>
      {onRetry && (
        <Button size="sm" variant="ghost" onClick={() => onRetry()}>
          <RotateCcw size={13} /> Retry
        </Button>
      )}
    </div>
  );
}

import { useEffect, useRef, useState } from 'react';
import { dateTime, shortSha } from '../../lib/format';
import { HoverCard } from './Tooltip';

const RESET_MS = 1600;

/**
 * A short commit SHA. Hover or focus shows the full SHA (and when it was indexed); a click or Enter copies the
 * full SHA and the chip says "Copied" for a moment. Copying is a real button, so it works by keyboard and on touch.
 */
export function CommitSha({ sha, at, atLabel = 'Indexed', className = '' }) {
  const [state, setState] = useState('idle');
  const timer = useRef(null);
  useEffect(() => () => clearTimeout(timer.current), []);

  if (!sha) return <span className={className}>commit unknown</span>;

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(sha);
      setState('copied');
    } catch {
      setState('failed');
    }
    clearTimeout(timer.current);
    timer.current = setTimeout(() => setState('idle'), RESET_MS);
  };

  const card = (
    <>
      <span className="block mono text-ink">{sha}</span>
      {at && (
        <span className="block text-ink-3 mt-1">
          {atLabel} {dateTime(at)}
        </span>
      )}
      <span className="block text-ink-3 mt-1">Click to copy the full SHA</span>
    </>
  );

  return (
    <HoverCard content={card}>
      <button type="button" className={`sha-chip mono ${className}`} onClick={copy} aria-label={`Commit ${shortSha(sha)}, copy full SHA`}>
        <span aria-live="polite">{state === 'copied' ? 'Copied' : state === 'failed' ? 'Copy failed' : shortSha(sha)}</span>
      </button>
    </HoverCard>
  );
}

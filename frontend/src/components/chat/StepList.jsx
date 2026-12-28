import { useEffect, useState } from 'react';
import { Check, ChevronRight, CircleAlert, Loader2, Square } from 'lucide-react';
import { stepLabel, workedSummary } from '../../lib/chatSteps';

/** A clock that ticks every `ms` while `ms` is set (null stops it). */
function useNow(ms) {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!ms) return undefined;
    const id = setInterval(() => setNow(Date.now()), ms);
    return () => clearInterval(id);
  }, [ms]);
  return now;
}

/**
 * Phase I: what the answer is doing, live (the backend's status events). While it works: a checklist with a spinner
 * and a seconds counter on the current step. Once text starts: one line, "Worked for 6.2 s, read 7 files", that can be
 * expanded again. On an error or Stop the list stays open and shows where it ended. Only stage changes are announced
 * to screen readers, never the ticking counter.
 */
export function StepList({ turn, hasText }) {
  const steps = (turn.steps ?? []).filter((s) => s.stage !== 'writing');
  const live = turn.status === 'retrieving' || turn.status === 'streaming';
  const writing = hasText || (turn.steps ?? []).some((s) => s.stage === 'writing');
  const ended = turn.status === 'error' || turn.status === 'stopped';
  const collapsedByDefault = writing || turn.status === 'done';
  const [expanded, setExpanded] = useState(false);
  const now = useNow(live && !writing ? 250 : null);

  if (!steps.length && !live) return null; // an answer without steps (older backend, cached demo)

  // before the first status event arrives, the first step is already shown
  const list = steps.length ? steps : [{ stage: 'understanding', detail: null }];
  const currentIndex = live && !writing ? list.length - 1 : ended ? list.length - 1 : -1;
  const seconds = Math.max(0, Math.floor((now - (turn.startedAt ?? now)) / 1000));
  // Phase I: announced only while the answer is in progress; once it ends, nothing stays in the live region (it was
  // copied along with the "Worked for …" line: "Writing the answerWorked for 9.6s")
  const announce = !live ? '' : currentIndex >= 0 ? stepLabel(list[currentIndex], live) : writing ? 'Writing the answer' : '';

  const items = (
    <ol className="steps-list">
      {list.map((step, i) => {
        const active = i === currentIndex && live;
        const failed = i === currentIndex && turn.status === 'error';
        const stopped = i === currentIndex && turn.status === 'stopped';
        return (
          <li key={`${step.stage}-${i}`} className={`step${active ? ' is-active' : ''}${failed ? ' is-failed' : ''}`}>
            <span className="step-icon" aria-hidden="true">
              {active ? (
                <Loader2 size={13} className="animate-spin motion-reduce:animate-none" />
              ) : failed ? (
                <CircleAlert size={13} />
              ) : stopped ? (
                <Square size={11} fill="currentColor" />
              ) : (
                <Check size={13} />
              )}
            </span>
            <span className="step-label">
              {stepLabel(step, active)}
              {stopped && ' (stopped)'}
            </span>
            {active && (
              <span className="step-clock mono" aria-hidden="true">
                {seconds}s
              </span>
            )}
          </li>
        );
      })}
    </ol>
  );

  return (
    <div className="steps" data-testid="steps">
      {/* stage changes only, never the counter */}
      <span className="sr-only" aria-live="polite">
        {announce}
      </span>
      {collapsedByDefault && !ended ? (
        <>
          <button type="button" className="steps-summary" aria-expanded={expanded} onClick={() => setExpanded((v) => !v)}>
            <ChevronRight size={13} aria-hidden="true" className={expanded ? 'rotate-90' : undefined} />
            {workedSummary(turn.steps, (turn.result?.latencyMs ?? null))}
          </button>
          {expanded && items}
        </>
      ) : (
        items
      )}
    </div>
  );
}

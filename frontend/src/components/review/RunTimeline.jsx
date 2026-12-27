import { Check, LoaderCircle, X } from 'lucide-react';

/**
 * The agent's tool calls, in order, as they happen. Steps come from lib/reviewMapping.js (live) or the
 * demo plan: {key, tool, label, state: 'done' | 'running' | 'failed' | 'pending', statusText, errorCode}.
 */
export function RunTimeline({ steps }) {
  if (!steps.length) {
    return <p className="px-5 pb-5 text-[13px] text-ink-3">No tool calls yet. Steps appear here as the agent takes them.</p>;
  }
  return (
    <ol className="steps" aria-label="Review steps">
      {steps.map((step) => {
        const state = step.state === 'done' ? 'is-done' : step.state === 'running' ? 'is-running' : step.state === 'failed' ? 'is-failed' : '';
        return (
          <li key={step.key ?? step.stepNo} className={`step ${state}`} aria-current={step.state === 'running' ? 'step' : undefined}>
            <span className="step-dot" aria-hidden="true">
              {step.state === 'done' ? (
                <Check size={12} strokeWidth={2.5} />
              ) : step.state === 'running' ? (
                <LoaderCircle size={12} className="spinner" />
              ) : step.state === 'failed' ? (
                <X size={12} strokeWidth={2.5} />
              ) : null}
            </span>
            <span className="min-w-0 truncate">
              {step.label}
              {step.state === 'failed' && (
                <span className="text-[11.5px] text-ink-3">
                  {' '}
                  · {step.statusText}
                  {step.errorCode ? ` (${step.errorCode})` : ''}
                </span>
              )}
            </span>
            <span className="step-name max-[560px]:hidden">{step.tool === 'report' ? 'validate' : step.tool}</span>
          </li>
        );
      })}
    </ol>
  );
}

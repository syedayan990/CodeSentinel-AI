/*
 * The live step list of an answer (Phase I): the backend's `status` events, in order.
 *   understanding -> (rewriting) -> searching -> reading {excerpts, files} -> thinking (heartbeats) -> writing
 * A step is {stage, detail, elapsedMs}. Detail holds counts only. Labels are English; the answer language follows
 * the question.
 */

export const STAGES = ['understanding', 'rewriting', 'searching', 'reading', 'thinking', 'writing'];

/** Adds a status event: a repeated stage (the thinking heartbeat) only updates its elapsed time. */
export function mergeStatus(steps, status) {
  if (!status || typeof status.stage !== 'string' || !STAGES.includes(status.stage)) return steps ?? [];
  const list = steps ?? [];
  const elapsedMs = Number.isFinite(status.elapsedMs) ? status.elapsedMs : null;
  const last = list[list.length - 1];
  if (last && last.stage === status.stage) {
    return [...list.slice(0, -1), { ...last, elapsedMs: elapsedMs ?? last.elapsedMs }];
  }
  const detail =
    status.detail && typeof status.detail === 'object'
      ? { excerpts: Number.isFinite(status.detail.excerpts) ? status.detail.excerpts : null, files: Number.isFinite(status.detail.files) ? status.detail.files : null }
      : null;
  return [...list, { stage: status.stage, detail, elapsedMs, startedMs: elapsedMs }];
}

function plural(n, one, many) {
  return `${n} ${n === 1 ? one : many}`;
}

/** The label of a step, finished ("Searched the code") or in progress ("Searching the code"). */
export function stepLabel(step, active) {
  switch (step.stage) {
    case 'understanding':
      return active ? 'Understanding the question' : 'Understood the question';
    case 'rewriting':
      return active ? 'Rewriting the search query' : 'Rewrote the search query';
    case 'searching':
      return active ? 'Searching the code' : 'Searched the code';
    case 'reading': {
      const e = step.detail?.excerpts;
      const f = step.detail?.files;
      const what = e != null && f != null ? `${plural(e, 'excerpt', 'excerpts')} from ${plural(f, 'file', 'files')}` : 'the excerpts';
      return active ? `Reading ${what}` : `Read ${what}`;
    }
    case 'thinking':
      return active ? 'Thinking…' : 'Thought it through';
    case 'writing':
      return active ? 'Writing the answer' : 'Wrote the answer';
    default:
      return step.stage;
  }
}

/** Files read (from the reading step), or null. */
export function filesRead(steps) {
  const reading = (steps ?? []).find((s) => s.stage === 'reading');
  return reading?.detail?.files ?? null;
}

/** "Worked for 6.2 s, read 7 files": the time until writing started (or the given end), and the files read. */
export function workedSummary(steps, endMs) {
  const writing = (steps ?? []).find((s) => s.stage === 'writing');
  const ms = writing?.startedMs ?? endMs ?? 0;
  const seconds = Math.max(0, ms) / 1000;
  const files = filesRead(steps);
  const time = seconds < 10 ? `${seconds.toFixed(1)} s` : `${Math.round(seconds)} s`;
  return files != null ? `Worked for ${time}, read ${plural(files, 'file', 'files')}` : `Worked for ${time}`;
}

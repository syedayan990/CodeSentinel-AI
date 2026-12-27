import { createContext, useContext } from 'react';

/*
 * Shared shape of DemoReview.jsx (timed simulation) and LiveReview.jsx (the agent-run API):
 *   isLive, run (see lib/reviewMapping.js mapRun; status 'IDLE' before a run), starting, startError,
 *   pollError, start(config), reset(), canCancel, cancel(),
 *   actions {status: 'idle'|'starting'|'running'|'settled'|'error', run, proposals, error}, draftActions(goal)
 * There is no list of past runs in either mode: the backend has no endpoint for it.
 */
export const ReviewContext = createContext(null);

export function useReview() {
  return useContext(ReviewContext);
}

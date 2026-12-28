import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { cancelAgentRun, draftActions as apiDraftActions, getReviewRun, listApprovals, startReviewRun } from '../services/codesentinelApi';
import { isActiveRun, isSettledActionRun, mapRun } from '../lib/reviewMapping';
import { ReviewContext } from './reviewStore';

/*
 * Authenticated PR review:
 *   POST /api/agent/runs                 -> 202 AgentRunResponse (QUEUED)
 *   GET  /api/agent/runs/{id}            polled while QUEUED/RUNNING
 *   POST /api/agent/runs/{id}/actions    drafts GitHub actions from a finished review; they become
 *                                        PENDING approvals and nothing is posted until one is approved
 *
 *   POST /api/agent-runs/{id}/cancel     (Phase K) cooperative cancel of a QUEUED/RUNNING run
 *
 * The current run's id lives in this tab's memory only.
 */

const POLL_MS = 2000;
const MAX_BACKOFF_MS = 20000;
const IDLE = { status: 'IDLE', isLive: true };
const NO_ACTIONS = { status: 'idle', run: null, proposals: null, error: null };

function errorInfo(error) {
  return {
    status: error?.status ?? 0,
    code: error?.code ?? 'UNKNOWN_ERROR',
    message: error?.message ?? 'Something went wrong.',
    retryAfterSeconds: error?.retryAfterSeconds ?? null,
    fieldErrors: error?.fieldErrors ?? null,
  };
}

export function LiveReviewProvider({ children }) {
  const [run, setRun] = useState(IDLE);
  const [starting, setStarting] = useState(false);
  const [startError, setStartError] = useState(null);
  const [pollError, setPollError] = useState(null);
  const [actions, setActions] = useState(NO_ACTIONS);
  const alive = useRef(true);
  const timers = useRef(new Set());
  const controllers = useRef(new Set());
  const generation = useRef(0); // bumps on start/reset so stale polls are ignored
  const config = useRef(null);

  useEffect(() => {
    alive.current = true;
    const t = timers.current;
    const c = controllers.current;
    return () => {
      alive.current = false;
      t.forEach(clearTimeout);
      t.clear();
      c.forEach((x) => x.abort());
      c.clear();
    };
  }, []);

  const later = useCallback((fn, ms) => {
    const id = setTimeout(() => {
      timers.current.delete(id);
      if (alive.current) fn();
    }, ms);
    timers.current.add(id);
  }, []);

  const call = useCallback(async (fn) => {
    const controller = new AbortController();
    controllers.current.add(controller);
    try {
      return await fn({ signal: controller.signal });
    } finally {
      controllers.current.delete(controller);
    }
  }, []);

  const poll = useCallback(
    (id, gen, failures = 0) => {
      later(async () => {
        if (gen !== generation.current) return;
        try {
          const response = await call((o) => getReviewRun(id, o));
          if (!alive.current || gen !== generation.current) return;
          setRun(mapRun(response, config.current));
          setPollError(null);
          if (isActiveRun(response.status)) poll(id, gen, 0);
        } catch (error) {
          if (error?.name === 'AbortError' || !alive.current || gen !== generation.current) return;
          setPollError(errorInfo(error));
          if (![401, 403, 404].includes(error?.status)) poll(id, gen, failures + 1);
        }
      }, failures ? Math.min(MAX_BACKOFF_MS, POLL_MS * 2 ** failures) : POLL_MS);
    },
    [call, later],
  );

  const start = useCallback(
    async (request) => {
      const gen = ++generation.current;
      setStarting(true);
      setStartError(null);
      setPollError(null);
      setActions(NO_ACTIONS);
      config.current = { repoFullName: request.repoFullName ?? null };
      try {
        const response = await call((o) =>
          startReviewRun({ repoId: request.repoId, goal: request.goal, prNumber: request.prNumber, maxSteps: request.maxSteps, maxTokens: request.maxTokens }, o),
        );
        if (!alive.current || gen !== generation.current) return { ok: false };
        setRun(mapRun(response, config.current));
        if (isActiveRun(response.status)) poll(response.id, gen);
        return { ok: true };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        const info = errorInfo(error);
        if (alive.current) setStartError(info);
        return { ok: false, error: info };
      } finally {
        if (alive.current) setStarting(false);
      }
    },
    [call, poll],
  );

  /**
   * Phase K: cancels the current QUEUED/RUNNING run on the server, then shows its final state. A run that finished
   * meanwhile (409) is simply shown as it is now.
   */
  const cancel = useCallback(async () => {
    const id = run.id;
    if (!id) return;
    const gen = generation.current;
    try {
      await call((o) => cancelAgentRun(id, o));
    } catch (error) {
      if (error?.name === 'AbortError' || !alive.current) return;
      if (error?.status !== 409) {
        setPollError(errorInfo(error));
        return;
      }
    }
    try {
      const response = await call((o) => getReviewRun(id, o));
      if (alive.current && gen === generation.current) {
        setRun(mapRun(response, config.current));
        setPollError(null);
      }
    } catch (error) {
      if (error?.name !== 'AbortError' && alive.current) setPollError(errorInfo(error));
    }
  }, [run.id, call]);

  /** Forgets the finished run in this tab. The run itself stays on the server. */
  const reset = useCallback(() => {
    generation.current += 1;
    setRun(IDLE);
    setStartError(null);
    setPollError(null);
    setActions(NO_ACTIONS);
  }, []);

  const pollAction = useCallback(
    (id, gen, failures = 0) => {
      later(async () => {
        if (gen !== generation.current) return;
        try {
          const response = await call((o) => getReviewRun(id, o));
          if (!alive.current || gen !== generation.current) return;
          if (!isSettledActionRun(response.status)) {
            setActions((a) => ({ ...a, status: 'running', run: response, error: null }));
            pollAction(id, gen, 0);
            return;
          }
          let proposals = null;
          try {
            const list = await call((o) => listApprovals({ runId: id }, o));
            proposals = Array.isArray(list) ? list.length : null;
          } catch {
            proposals = null; // the count is optional; the Approvals page has the list
          }
          if (alive.current && gen === generation.current) setActions({ status: 'settled', run: response, proposals, error: null });
        } catch (error) {
          if (error?.name === 'AbortError' || !alive.current || gen !== generation.current) return;
          setActions((a) => ({ ...a, error: errorInfo(error) }));
          if (![401, 403, 404].includes(error?.status)) pollAction(id, gen, failures + 1);
        }
      }, failures ? Math.min(MAX_BACKOFF_MS, POLL_MS * 2 ** failures) : POLL_MS);
    },
    [call, later],
  );

  const draftActions = useCallback(
    async (goal) => {
      if (!run.id) return { ok: false };
      const gen = generation.current;
      setActions({ status: 'starting', run: null, proposals: null, error: null });
      try {
        const response = await call((o) => apiDraftActions(run.id, goal, o));
        if (!alive.current || gen !== generation.current) return { ok: false };
        setActions({ status: 'running', run: response, proposals: null, error: null });
        pollAction(response.id, gen);
        return { ok: true };
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false };
        const info = errorInfo(error);
        if (alive.current) setActions({ status: 'error', run: null, proposals: null, error: info });
        return { ok: false, error: info };
      }
    },
    [run.id, call, pollAction],
  );

  const value = useMemo(
    () => ({
      isLive: true,
      run,
      starting,
      startError,
      pollError,
      start,
      reset,
      canCancel: isActiveRun(run.status),
      cancel,
      actions,
      draftActions,
    }),
    [run, starting, startError, pollError, start, reset, cancel, actions, draftActions],
  );
  return <ReviewContext.Provider value={value}>{children}</ReviewContext.Provider>;
}

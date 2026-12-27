import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { DEMO_REVIEW_META, DEMO_REVIEW_REPORT, REVIEW_STEP_PLAN } from '../data/review';
import { ReviewContext } from './reviewStore';

/*
 * DEMO PR review run (simulated in this tab, no network). Mirrors the lifecycle of
 * POST /api/agent/runs + polling GET /api/agent/runs/{id}: QUEUED -> RUNNING (steps) -> COMPLETED.
 * Kept in context so a running review survives navigation.
 */

const IDLE = { status: 'IDLE', config: null, steps: [], result: null, meta: null, startedAt: null, finishedAt: null };
const STATE = { DONE: 'done', RUNNING: 'running', PENDING: 'pending' };
const NO_ACTIONS = { status: 'idle', run: null, proposals: null, error: null };

export function DemoReviewProvider({ children }) {
  const [sim, setSim] = useState(IDLE);
  const timer = useRef(null);

  const start = useCallback((config) => {
    const advance = (index) => {
      if (index >= REVIEW_STEP_PLAN.length) {
        setSim((current) => ({
          ...current,
          status: 'COMPLETED',
          steps: current.steps.map((s) => ({ ...s, status: 'DONE' })),
          result: DEMO_REVIEW_REPORT,
          finishedAt: new Date().toISOString(),
        }));
        return;
      }
      setSim((current) => ({
        ...current,
        status: 'RUNNING',
        steps: current.steps.map((s, i) => ({ ...s, status: i < index ? 'DONE' : i === index ? 'RUNNING' : 'PENDING' })),
      }));
      timer.current = setTimeout(() => advance(index + 1), REVIEW_STEP_PLAN[index].ms);
    };

    clearTimeout(timer.current);
    setSim({
      status: 'QUEUED',
      config,
      steps: REVIEW_STEP_PLAN.map((s, i) => ({ ...s, stepNo: i + 1, status: 'PENDING' })),
      result: null,
      meta: { ...DEMO_REVIEW_META, prNumber: config.prNumber },
      startedAt: new Date().toISOString(),
      finishedAt: null,
    });
    timer.current = setTimeout(() => advance(0), 600);
    return Promise.resolve({ ok: true });
  }, []);

  const cancel = useCallback(() => {
    clearTimeout(timer.current);
    setSim((current) => ({ ...current, status: 'CANCELLED', finishedAt: new Date().toISOString() }));
  }, []);

  const reset = useCallback(() => {
    clearTimeout(timer.current);
    setSim(IDLE);
  }, []);

  useEffect(() => () => clearTimeout(timer.current), []);

  const run = useMemo(() => {
    if (sim.status === 'IDLE') return { status: 'IDLE', isLive: false };
    const steps = sim.steps.map((s) => ({ key: `step-${s.stepNo}`, stepNo: s.stepNo, tool: s.tool, label: s.label, state: STATE[s.status], statusText: '' }));
    const complete = sim.status === 'COMPLETED';
    return {
      isLive: false,
      id: null,
      status: sim.status,
      repoId: sim.config.repoId,
      repoFullName: sim.config.repoFullName ?? null,
      prNumber: sim.config.prNumber,
      goal: sim.config.goal,
      meta: sim.meta,
      steps,
      maxSteps: steps.length,
      stepsUsed: steps.filter((s) => s.state === 'done').length,
      model: complete ? sim.meta.model : null,
      totalTokens: complete ? sim.meta.totalTokens : null,
      errorCode: null,
      createdAt: sim.startedAt,
      startedAt: sim.startedAt,
      finishedAt: sim.finishedAt,
      result: sim.result,
      taintLabels: complete ? sim.meta.taintLabels : [],
    };
  }, [sim]);

  const value = useMemo(
    () => ({
      isLive: false,
      run,
      starting: false,
      startError: null,
      pollError: null,
      start,
      reset,
      canCancel: true,
      cancel,
      actions: NO_ACTIONS,
      draftActions: null,
    }),
    [run, start, reset, cancel],
  );
  return <ReviewContext.Provider value={value}>{children}</ReviewContext.Provider>;
}

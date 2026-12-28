/*
 * Maps AgentRunResponse (agent/api/AgentRunResponse) onto the review screen's components.
 * Every value comes from the response; nothing is filled in when the backend did not send it.
 *
 *   run.status      AgentRunStatus: QUEUED RUNNING COMPLETED INCOMPLETE STEP_LIMIT_REACHED
 *                   BUDGET_EXCEEDED FAILED WAITING_APPROVAL EXECUTING
 *   step            {stepNo, tool, status (AgentStepStatus: STARTED OK ERROR REJECTED INTERRUPTED),
 *                    outputChars, errorCode, startedAt, durationMs}
 *   result          ReviewReport {summary, findings[ValidatedFinding], validation} or null
 *   tools           agent/tools: getPrDiff, readFile, searchCode (review), createIssue, commentOnPr (action)
 */

export const TOOL_LABEL = {
  getPrDiff: 'Read the pull request diff',
  readFile: 'Open a file at the head commit',
  searchCode: 'Search the indexed code',
  createIssue: 'Draft a GitHub issue',
  commentOnPr: 'Draft a pull request comment',
};

const STEP_STATE = { STARTED: 'running', OK: 'done', ERROR: 'failed', REJECTED: 'failed', INTERRUPTED: 'failed' };

export const STEP_STATUS_TEXT = {
  STARTED: 'Running',
  OK: 'Done',
  ERROR: 'The tool reported an error',
  REJECTED: 'Refused by a guardrail',
  INTERRUPTED: 'Interrupted',
};

export const RUN_STATUS = {
  QUEUED: { label: 'Queued', tone: undefined },
  RUNNING: { label: 'Reviewing', tone: 'info' },
  COMPLETED: { label: 'Completed', tone: 'ok' },
  INCOMPLETE: { label: 'Incomplete', tone: 'warn' },
  STEP_LIMIT_REACHED: { label: 'Step limit reached', tone: 'warn' },
  BUDGET_EXCEEDED: { label: 'Token budget reached', tone: 'warn' },
  FAILED: { label: 'Failed', tone: 'danger' },
  WAITING_APPROVAL: { label: 'Waiting for approval', tone: 'warn' },
  EXECUTING: { label: 'Executing', tone: 'info' },
  CANCELLED: { label: 'Cancelled', tone: undefined }, // Phase K: POST /api/agent-runs/{id}/cancel (also demo)
};

const ACTIVE = new Set(['QUEUED', 'RUNNING', 'EXECUTING']);
const SEVERITIES = new Set(['LOW', 'MEDIUM', 'HIGH', 'CRITICAL']);

/** True while the backend is still working on the run (keep polling). */
export function isActiveRun(status) {
  return ACTIVE.has(status);
}

/** For a review run: still producing its report. An ACTION run also counts as settled at WAITING_APPROVAL. */
export function isSettledActionRun(status) {
  return Boolean(status) && status !== 'QUEUED' && status !== 'RUNNING';
}

export function mapStep(step) {
  const tool = typeof step?.tool === 'string' ? step.tool : 'unknown';
  return {
    key: `step-${step?.stepNo}`,
    stepNo: step?.stepNo ?? null,
    tool,
    label: TOOL_LABEL[tool] ?? `Run ${tool}`,
    state: STEP_STATE[step?.status] ?? 'pending',
    statusText: STEP_STATUS_TEXT[step?.status] ?? step?.status ?? '',
    errorCode: step?.errorCode ?? null,
    durationMs: typeof step?.durationMs === 'number' ? step.durationMs : null,
  };
}

export function mapFinding(finding) {
  const severity = String(finding?.severity ?? '').toUpperCase();
  return {
    file: finding?.file ?? '',
    line: typeof finding?.line === 'number' ? finding.line : null,
    scope: finding?.scope ?? (typeof finding?.line === 'number' ? 'LINE' : 'FILE'),
    severity: SEVERITIES.has(severity) ? severity : 'LOW',
    title: finding?.title ?? '',
    explanation: finding?.explanation ?? '',
    suggestion: finding?.suggestion || null,
  };
}

export function mapReport(report) {
  if (!report || typeof report !== 'object') return null;
  const v = report.validation;
  return {
    summary: typeof report.summary === 'string' ? report.summary : '',
    findings: Array.isArray(report.findings) ? report.findings.map(mapFinding) : [],
    validation:
      v && typeof v === 'object'
        ? {
            received: v.received ?? 0,
            accepted: v.accepted ?? 0,
            rejected: v.rejected && typeof v.rejected === 'object' ? v.rejected : {},
            summaryTruncated: Boolean(v.summaryTruncated),
          }
        : null,
  };
}

/** The normalised run the review page renders, from an AgentRunResponse. */
export function mapRun(response, config = null) {
  return {
    isLive: true,
    id: response.id,
    status: response.status,
    repoId: response.repoId,
    repoFullName: config?.repoFullName ?? null,
    prNumber: response.prNumber,
    goal: response.goal,
    meta: null,
    steps: Array.isArray(response.steps) ? response.steps.map(mapStep) : [],
    maxSteps: response.maxSteps ?? null,
    stepsUsed: response.stepsUsed ?? 0,
    model: response.model ?? null,
    totalTokens: typeof response.totalTokens === 'number' ? response.totalTokens : null,
    errorCode: response.errorCode ?? null,
    createdAt: response.createdAt ?? null,
    startedAt: response.startedAt ?? null,
    finishedAt: response.finishedAt ?? null,
    result: mapReport(response.result),
    taintLabels: Array.isArray(response.taintLabels) ? response.taintLabels : [],
  };
}

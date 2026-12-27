import { describe, expect, it } from 'vitest';
import { isActiveRun, isSettledActionRun, mapFinding, mapReport, mapRun, mapStep } from '../reviewMapping';
import { REPORT, agentRun } from '../../test/fixtures';

describe('reviewMapping (AgentRunResponse -> review screen)', () => {
  it('maps backend step fields and statuses to readable timeline entries', () => {
    expect(mapStep({ stepNo: 1, tool: 'getPrDiff', status: 'OK', outputChars: 900, errorCode: null, startedAt: 'x', durationMs: 120 })).toMatchObject({
      key: 'step-1',
      label: 'Read the pull request diff',
      state: 'done',
      durationMs: 120,
    });
    expect(mapStep({ stepNo: 2, tool: 'readFile', status: 'STARTED' })).toMatchObject({ label: 'Open a file at the head commit', state: 'running' });
    expect(mapStep({ stepNo: 3, tool: 'searchCode', status: 'REJECTED', errorCode: 'PATH_NOT_ALLOWED' })).toMatchObject({
      label: 'Search the indexed code',
      state: 'failed',
      statusText: 'Refused by a guardrail',
      errorCode: 'PATH_NOT_ALLOWED',
    });
    expect(mapStep({ stepNo: 4, tool: 'commentOnPr', status: 'ERROR' })).toMatchObject({ label: 'Draft a pull request comment', state: 'failed' });
    expect(mapStep({ stepNo: 5, tool: 'createIssue', status: 'INTERRUPTED' })).toMatchObject({ label: 'Draft a GitHub issue', statusText: 'Interrupted' });
    // Unknown values are shown as they are, never replaced with invented text
    expect(mapStep({ stepNo: 6, tool: 'newTool', status: 'SOMETHING' })).toMatchObject({ label: 'Run newTool', state: 'pending', statusText: 'SOMETHING' });
  });

  it('maps findings, keeping file-level findings without a line', () => {
    const report = mapReport(REPORT);
    expect(report.summary).toBe(REPORT.summary);
    expect(report.findings).toHaveLength(2);
    expect(report.findings[0]).toEqual({ ...REPORT.findings[0] });
    expect(report.findings[1]).toMatchObject({ line: null, scope: 'FILE', severity: 'LOW', suggestion: null });
    expect(report.validation).toEqual(REPORT.validation);
    expect(mapFinding({ file: 'a', line: 3, severity: 'high', title: 't', explanation: 'e' })).toMatchObject({ severity: 'HIGH', scope: 'LINE' });
    expect(mapReport(null)).toBeNull();
    expect(mapReport({ summary: 's', findings: [] }).validation).toBeNull();
  });

  it('maps a run without filling in what the backend did not send', () => {
    const run = mapRun(agentRun({ status: 'COMPLETED', model: 'gpt-x', totalTokens: 1234, taintLabels: ['UNTRUSTED_REPO_CONTENT'], result: REPORT }), { repoFullName: 'o/r' });
    expect(run).toMatchObject({ isLive: true, status: 'COMPLETED', prNumber: 57, model: 'gpt-x', totalTokens: 1234, repoFullName: 'o/r', meta: null });
    expect(run.taintLabels).toEqual(['UNTRUSTED_REPO_CONTENT']);
    const queued = mapRun(agentRun());
    expect(queued).toMatchObject({ model: null, totalTokens: null, result: null, steps: [] });
  });

  it('knows which statuses are still running', () => {
    expect(['QUEUED', 'RUNNING', 'EXECUTING'].every(isActiveRun)).toBe(true);
    expect(['COMPLETED', 'INCOMPLETE', 'STEP_LIMIT_REACHED', 'BUDGET_EXCEEDED', 'FAILED', 'WAITING_APPROVAL'].some(isActiveRun)).toBe(false);
    expect(isSettledActionRun('WAITING_APPROVAL')).toBe(true);
    expect(isSettledActionRun('RUNNING')).toBe(false);
  });
});

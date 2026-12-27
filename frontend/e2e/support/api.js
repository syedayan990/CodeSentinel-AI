import { handoff, tokenFor } from './handoff.js';
import { eventually } from './inspection.js';

/*
 * Scenario SETUP through the application's real public API (the same endpoints the UI uses), as the seeded user.
 * Used only to reach a starting state (for example a PENDING approval); the behaviour under test is always driven
 * through the browser. Tokens go in the Authorization header only.
 */

export async function api(login, method, path, body) {
  const response = await fetch(new URL(path, handoff().appBaseUrl), {
    method,
    headers: {
      Authorization: `Bearer ${tokenFor(login)}`,
      Accept: 'application/json',
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await response.text();
  return { status: response.status, body: parseJson(text) };
}

function parseJson(text) {
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

export async function connectAndIndex(login, fullName) {
  const repos = await api(login, 'GET', '/api/repos');
  let repo = repos.body.find((r) => r.fullName === fullName);
  if (!repo) {
    const created = await api(login, 'POST', '/api/repos', { fullName });
    if (created.status !== 201) throw new Error(`connect ${fullName} answered ${created.status}`);
    repo = created.body;
  }
  if (repo.status !== 'READY') {
    const job = await api(login, 'POST', `/api/repos/${repo.id}/index`);
    if (job.status !== 202) throw new Error(`index ${fullName} answered ${job.status}`);
    await eventually(() => api(login, 'GET', `/api/index-jobs/${job.body.id}`), (r) => ['DONE', 'FAILED'].includes(r.body?.status), {
      timeout: 120_000,
      what: `index job of ${fullName}`,
    }).then((r) => {
      if (r.body.status !== 'DONE') throw new Error(`index job of ${fullName} ended ${r.body.status}`);
    });
  }
  return repo;
}

export async function waitForRun(login, runId, done, what) {
  return eventually(() => api(login, 'GET', `/api/agent/runs/${runId}`), (r) => done(r.body?.status), { timeout: 120_000, what });
}

/** connect + index + completed review + drafted proposal -> the PENDING approval (ApprovalView). */
export async function pendingApproval(login, fixture, { comment = true } = {}) {
  const fullName = `e2e-org/${fixture.name}`;
  const repo = await connectAndIndex(login, fullName);
  const run = await api(login, 'POST', '/api/agent/runs', { repoId: repo.id, goal: 'Review for correctness.', prNumber: fixture.pr, maxSteps: 8 });
  if (run.status !== 202) throw new Error(`review answered ${run.status}`);
  const review = await waitForRun(login, run.body.id, (s) => !['QUEUED', 'RUNNING'].includes(s), 'review run');
  if (review.body.status !== 'COMPLETED') throw new Error(`review ended ${review.body.status}`);
  const goal = comment ? 'Post the high findings as a pull request comment.' : 'Open an issue for the high finding.';
  const action = await api(login, 'POST', `/api/agent/runs/${run.body.id}/actions`, { goal });
  if (action.status !== 202) throw new Error(`draft answered ${action.status}`);
  await waitForRun(login, action.body.id, (s) => s && !['QUEUED', 'RUNNING'].includes(s), 'action run');
  const list = await api(login, 'GET', `/api/approvals?runId=${action.body.id}`);
  if (list.body?.length !== 1) throw new Error(`expected one proposal, found ${list.body?.length}`);
  return { repo, reviewRunId: run.body.id, actionRunId: action.body.id, approval: list.body[0] };
}

export const FIXTURES = {
  ledger: { name: 'ledger-api', pr: 12 },
  billing: { name: 'billing-worker', pr: null },
  attack: { name: 'petclinic-attack', pr: 7 },
};

import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { api, connectAndIndex } from './support/api.js';
import { eventually, githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 8: drafting a GitHub action from a finished review creates a PENDING approval and writes nothing to GitHub.
test('drafts a PR comment proposal that waits for approval; another user cannot see it', async ({ page, browserGuard }) => {
  const login = 'e2e-draft';
  await connectAndIndex(login, 'e2e-org/ledger-api');
  const before = await inspect.db(login);
  const ghSeq = await githubSeq();

  await signIn(page, tokenFor(login));
  await openPage(page, 'PR Review');
  await page.getByLabel(/pull request/i).fill('12');
  await page.getByRole('button', { name: /start review/i }).click();
  await expect(page.getByRole('region', { name: /review run/i }).getByText('Completed')).toBeVisible({ timeout: 120_000 });
  const draft = page.getByRole('region', { name: /draft github actions/i });
  await draft.getByRole('button', { name: /draft proposals/i }).click();
  await expect(draft.getByText(/1 proposal drafted/i)).toBeVisible({ timeout: 120_000 });
  await draft.getByRole('button', { name: /review proposed actions/i }).click();
  const detail = page.getByRole('region', { name: /^proposal$/i });
  await expect(detail.getByText('Pending')).toBeVisible();
  await expect(detail.getByText(/comment on pull request/i)).toBeVisible();
  await expect(page.getByText('Needs care')).toHaveCount(0);           // UNTRUSTED_REPO_CONTENT alone: no acknowledgement

  expect(browserGuard.apiCalls.some((c) => c.method === 'POST' && /^\/api\/agent\/runs\/[0-9a-f-]+\/actions$/.test(c.path))).toBe(true);
  const after = await eventually(() => inspect.db(login), (d) => d.approvals.length > before.approvals.length, { what: 'approval row' });
  const approval = after.approvals.at(-1);
  expect(approval).toMatchObject({ status: 'PENDING', action_type: 'COMMENT_ON_PR', pr_number: 12 });
  expect(approval.taint_labels).toContain('UNTRUSTED_REPO_CONTENT');
  expect(approval.taint_labels).not.toContain('INJECTION_SUSPECTED');
  expect(approval.risk_flags).toBe('{}');
  expect(after.agentRuns.at(-1)).toMatchObject({ run_kind: 'ACTION', status: 'WAITING_APPROVAL' });
  expect(after.audit.map((a) => a.action)).toContain('APPROVAL_REQUESTED');
  expect(after.outbox).toHaveLength(before.outbox.length);
  expect((await githubSince(ghSeq)).filter((e) => e.method !== 'GET')).toEqual([]);

  // isolation: the other owner gets 404 for this proposal and does not see it listed
  expect((await api('e2e-other', 'GET', `/api/approvals/${approval.id}`)).status).toBe(404);
  const others = await api('e2e-other', 'GET', '/api/approvals?status=PENDING');
  expect(others.body.map((a) => a.id)).not.toContain(approval.id);
});

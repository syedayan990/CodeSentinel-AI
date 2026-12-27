import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { FIXTURES, pendingApproval } from './support/api.js';
import { githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 10: rejecting a proposal never writes to GitHub and creates no outbox row.
test('rejects after confirmation; no outbox row and no GitHub write', async ({ page, browserGuard }) => {
  const login = 'e2e-reject';
  const { approval } = await pendingApproval(login, FIXTURES.ledger);
  const ghSeq = await githubSeq();

  await signIn(page, tokenFor(login));
  await openPage(page, 'Approvals');
  await page.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^reject$/i }).click();
  await page.getByRole('dialog').getByRole('button', { name: /^reject$/i }).click();
  await expect(page.getByText(/nothing waiting for you/i)).toBeVisible();
  await page.getByRole('tab', { name: /rejected/i }).click();
  await expect(page.getByText(/rejected\. nothing was posted/i)).toBeVisible();

  expect(browserGuard.apiCalls).toContainEqual({ method: 'POST', path: `/api/approvals/${approval.id}` });
  await page.waitForTimeout(6_000);                                       // three outbox poll intervals (2 s each)
  const db = await inspect.db(login);
  expect(db.approvals.find((a) => a.id === approval.id)).toMatchObject({ status: 'REJECTED' });
  expect(db.outbox).toEqual([]);
  expect(db.audit.map((a) => a.action)).toContain('REJECTED');
  expect((await githubSince(ghSeq)).filter((e) => e.method !== 'GET')).toEqual([]);
});

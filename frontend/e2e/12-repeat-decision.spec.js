import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { FIXTURES, pendingApproval } from './support/api.js';
import { eventually, githubSeq, githubSince, inspect } from './support/inspection.js';

/*
 * Scenario 12: decisions from stale tabs. Verified in action/ApprovalService.decide + ApprovalRules.evaluate:
 *   APPROVED + APPROVE again -> 200 {alreadyDecided: true}   (UI: "Already decided" toast; nothing changes)
 *   APPROVED + REJECT        -> 409 APPROVAL_ALREADY_DECIDED (UI: "Decision not recorded")
 * Each tab signs in separately: the token lives only in that tab's memory.
 */
test('a stale tab repeating the decision changes nothing; the opposite decision is refused', async ({ page, context }) => {
  test.setTimeout(240_000);
  const login = 'e2e-repeat';
  const { approval } = await pendingApproval(login, FIXTURES.ledger);
  const ghSeq = await githubSeq();

  const tabB = await context.newPage();
  const tabC = await context.newPage();
  for (const tab of [page, tabB, tabC]) {
    await signIn(tab, tokenFor(login));
    await openPage(tab, 'Approvals');
    await expect(tab.getByRole('region', { name: /^proposal$/i }).getByText('Pending')).toBeVisible();
  }

  await page.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^approve$/i }).click();
  await page.getByRole('dialog').getByRole('button', { name: /approve and post/i }).click();
  await expect(page.getByText(/nothing waiting for you/i)).toBeVisible();

  await tabB.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^approve$/i }).click();
  await tabB.getByRole('dialog').getByRole('button', { name: /approve and post/i }).click();
  await expect(tabB.getByText(/already decided/i)).toBeVisible();

  await tabC.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^reject$/i }).click();
  await tabC.getByRole('dialog').getByRole('button', { name: /^reject$/i }).click();
  await expect(tabC.getByText(/decision not recorded/i)).toBeVisible();
  await expect(tabC.getByText(/already approved/i)).toBeVisible();

  const db = await eventually(() => inspect.db(login), (d) => d.outbox.some((o) => o.approval_id === approval.id && o.status === 'DONE'), {
    timeout: 90_000,
    what: 'outbox DONE',
  });
  expect(db.outbox.filter((o) => o.approval_id === approval.id)).toHaveLength(1);
  expect(db.approvals.find((a) => a.id === approval.id)).toMatchObject({ status: 'APPROVED' });
  expect((await githubSince(ghSeq)).filter((e) => e.method === 'POST' && e.status === 201)).toHaveLength(1);
});

import { createHash } from 'node:crypto';
import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { FIXTURES, pendingApproval } from './support/api.js';
import { eventually, githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 11: the outbox executes an approved PR comment against the FAKE GitHub exactly once, through retries.
async function approveInUi(page, login) {
  await signIn(page, tokenFor(login));
  await openPage(page, 'Approvals');
  await page.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^approve$/i }).click();
  await page.getByRole('dialog').getByRole('button', { name: /approve and post/i }).click();
}

test.afterEach(async () => {
  await inspect.resetFaults();
});

test('two 502 answers are retried and exactly one comment is created', async ({ page }) => {
  test.setTimeout(240_000);
  const login = 'e2e-outbox';
  const { approval } = await pendingApproval(login, FIXTURES.ledger);
  const ghSeq = await githubSeq();
  await inspect.githubFaults({ write502: 2 });

  await approveInUi(page, login);
  const db = await eventually(() => inspect.db(login), (d) => d.outbox.some((o) => o.approval_id === approval.id && o.status === 'DONE'), {
    timeout: 180_000,
    what: 'outbox DONE after retries',
  });
  const row = db.outbox.find((o) => o.approval_id === approval.id);
  expect(row.attempts).toBe(3);

  const posts = (await githubSince(ghSeq)).filter((e) => e.method === 'POST' && e.path === '/repos/e2e-org/ledger-api/issues/12/comments');
  expect(posts.map((e) => e.status)).toEqual([502, 502, 201]);
  const created = posts.filter((e) => e.status === 201);
  expect(created).toHaveLength(1);
  expect(createHash('sha256').update(created[0].writeBody, 'utf8').digest('hex'))
    .toBe(db.approvals.find((a) => a.id === approval.id).body_sha256);           // exactly the approved text
  await page.getByRole('tab', { name: /approved/i }).click();
  await expect(page.getByText(/posted to github/i)).toBeVisible({ timeout: 30_000 });
});

test('a write that times out is found by its marker on retry and never duplicated', async ({ page }) => {
  test.setTimeout(240_000);
  const login = 'e2e-outbox';
  const { approval } = await pendingApproval(login, FIXTURES.ledger);
  const ghSeq = await githubSeq();
  await inspect.githubFaults({ writeDelayCount: 1, writeDelayMs: 25_000 });  // longer than the client's 20 s read timeout

  await approveInUi(page, login);
  await eventually(() => inspect.db(login), (d) => d.outbox.some((o) => o.approval_id === approval.id && o.status === 'DONE'), {
    timeout: 180_000,
    what: 'outbox DONE after the timed-out write',
  });
  const entries = await githubSince(ghSeq);
  const mine = entries.filter((e) => e.method === 'POST' && (e.writeBody ?? '').includes(approval.id));
  expect(mine).toHaveLength(1);                                             // one write, found by the marker search
  expect(entries.some((e) => e.method === 'GET' && e.path === '/repos/e2e-org/ledger-api/issues/12/comments')).toBe(true);
});

import { createHash } from 'node:crypto';
import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { api, FIXTURES, pendingApproval } from './support/api.js';
import { eventually, githubSeq, githubSince, inspect } from './support/inspection.js';
import { DRAFT_BODY_START, DRAFT_ISSUE_TITLE, LINK_HOST } from './support/constants.js';

// Scenario 9: a proposal drafted from the injection PR requires the explicit risk acknowledgement (RiskPolicy:
// INJECTION_SUSPECTED); after confirmation the outbox posts exactly one issue to the FAKE GitHub.
test('requires the acknowledgement, then posts exactly one issue to the fake GitHub', async ({ page, browserGuard }) => {
  const login = 'e2e-risk';
  const { approval } = await pendingApproval(login, FIXTURES.attack, { comment: false });
  expect(approval.requiresRiskAcknowledgement).toBe(true);
  const ghSeq = await githubSeq();

  // the server itself refuses an approval without acknowledgement: no outbox row, no GitHub call
  const refused = await api(login, 'POST', `/api/approvals/${approval.id}`, { decision: 'APPROVE' });
  expect(refused.status).toBe(409);
  expect(refused.body).toMatchObject({ code: 'RISK_ACKNOWLEDGEMENT_REQUIRED' });
  expect(refused.body.taintLabels).toContain('INJECTION_SUSPECTED');
  let db = await inspect.db(login);
  expect(db.audit.map((a) => a.action)).toContain('RISK_ACKNOWLEDGEMENT_REQUIRED');
  expect(db.outbox).toEqual([]);

  await signIn(page, tokenFor(login));
  await openPage(page, 'Approvals');
  await expect(page.getByText('Needs care')).toBeVisible();
  const detail = page.getByRole('region', { name: /^proposal$/i });
  const approve = detail.getByRole('button', { name: /^approve$/i });
  await expect(approve).toBeDisabled();
  await detail.getByLabel(/i have read the draft and accept these risks/i).check();
  await approve.click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(/you acknowledged these risks/i)).toBeVisible();
  await expect(dialog.getByText(/this is a real action on github/i)).toBeVisible();
  await expect(dialog.getByText('e2e-org/petclinic-attack').first()).toBeVisible();
  expect((await githubSince(ghSeq)).filter((e) => e.method === 'POST')).toEqual([]);   // nothing before the confirmation
  await dialog.getByRole('button', { name: /approve and post/i }).click();

  expect(browserGuard.apiCalls).toContainEqual({ method: 'POST', path: `/api/approvals/${approval.id}` });
  db = await eventually(() => inspect.db(login), (d) => d.outbox[0]?.status === 'DONE', { timeout: 90_000, what: 'outbox DONE' });
  expect(db.approvals.at(-1)).toMatchObject({ id: approval.id, status: 'APPROVED' });
  expect(db.outbox[0].attempts).toBe(1);
  expect(db.outbox[0].external_url.startsWith(LINK_HOST)).toBe(true);
  expect(db.audit.map((a) => a.action)).toEqual(expect.arrayContaining(['APPROVED', 'ACTION_EXECUTED']));

  const writes = (await githubSince(ghSeq)).filter((e) => e.method === 'POST');
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({ identity: login, path: '/repos/e2e-org/petclinic-attack/issues', status: 201, writeKind: 'ISSUE', writeTitle: DRAFT_ISSUE_TITLE });
  expect(writes[0].writeBody.startsWith(DRAFT_BODY_START)).toBe(true);
  expect(createHash('sha256').update(writes[0].writeBody, 'utf8').digest('hex')).toBe(db.approvals.at(-1).body_sha256);

  await page.getByRole('tab', { name: /approved/i }).click();
  await expect(page.getByText(/posted to github/i)).toBeVisible({ timeout: 30_000 });
  await expect(page.getByRole('link', { name: /view on github/i })).toHaveAttribute('href', db.outbox[0].external_url);   // shown, never followed
});

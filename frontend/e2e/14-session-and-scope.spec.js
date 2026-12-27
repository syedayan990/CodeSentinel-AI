import { test, expect, signIn, openPage } from './support/fixtures.js';
import { handoff, readShortToken, tokenFor } from './support/handoff.js';
import { FIXTURES, pendingApproval } from './support/api.js';
import { githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 14: expired JWT, invalid JWT and the GitHub scope upgrade.

test('a 20-second token expires in the browser and returns to sign-in with a notice', async ({ page }) => {
  await inspect.mintShortToken();                        // written to the owner-only hand-off directory, not returned
  await signIn(page, readShortToken());
  await expect(page).toHaveURL(/#\/login$/, { timeout: 40_000 });
  await expect(page.getByText(/your session expired/i)).toBeVisible();
});

test('a token signed with a different secret is refused by the backend (401)', async ({ page, browserGuard }) => {
  await page.goto('/#/login');
  await page.getByLabel(/paste the access token/i).fill(handoff().wrongSecretToken);
  await page.getByRole('button', { name: /continue/i }).click();
  await expect(page.getByRole('alert')).toContainText(/expired or is not valid|invalid/i);
  await expect(page).toHaveURL(/#\/login$/);
  expect(browserGuard.apiCalls).toContainEqual({ method: 'GET', path: '/api/me' });
});

test('approving without the GitHub write scope asks for an upgrade; nothing is approved or posted', async ({ page }) => {
  const login = 'e2e-limited';
  const { approval } = await pendingApproval(login, FIXTURES.ledger);
  const ghSeq = await githubSeq();
  await signIn(page, tokenFor(login));
  await openPage(page, 'Approvals');
  await page.getByRole('region', { name: /^proposal$/i }).getByRole('button', { name: /^approve$/i }).click();
  await page.getByRole('dialog').getByRole('button', { name: /approve and post/i }).click();

  const link = page.getByRole('link', { name: /grant .+ on github/i });
  await expect(link).toBeVisible();
  await expect(link).toHaveAttribute('href', /^http:\/\/127\.0\.0\.1:18080\/oauth2\/authorization\/github\?scope_upgrade=/);
  await expect(page.getByRole('region', { name: /^proposal$/i }).getByText('Pending')).toBeVisible();   // never clicked

  const db = await inspect.db(login);
  expect(db.approvals.find((a) => a.id === approval.id)).toMatchObject({ status: 'PENDING' });
  expect(db.outbox).toEqual([]);
  expect(db.audit.map((a) => a.action)).toContain('SCOPE_UPGRADE_REQUIRED');
  const gh = (await githubSince(ghSeq)).filter((e) => e.identity === login);
  expect(gh.map((e) => `${e.method} ${e.path}`)).toContain('GET /user');   // the scope probe
  expect(gh.filter((e) => e.method !== 'GET')).toEqual([]);
});

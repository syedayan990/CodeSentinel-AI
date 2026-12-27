import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { connectAndIndex } from './support/api.js';
import { githubSeq, githubSince, inspect, openaiSeq, openaiSince } from './support/inspection.js';

// Scenario 13: real backend failures surface in the UI with a working retry (no frontend mocking).
test.afterEach(async () => {
  await inspect.resetFaults();
});

test('a GitHub listing failure shows an error, and Try again recovers', async ({ page, browserGuard }) => {
  const login = 'e2e-listfail';
  const ghSeq = await githubSeq();
  await inspect.githubFaults({ listRepos503: 1 });
  await signIn(page, tokenFor(login));
  await openPage(page, 'Repositories');
  await page.getByRole('button', { name: /connect repository/i }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(/couldn't load your github repositories/i)).toBeVisible();
  await dialog.getByRole('button', { name: /try again/i }).click();
  await expect(dialog.getByRole('option', { name: /e2e-org\/ledger-api/i })).toBeVisible();

  const listing = (await githubSince(ghSeq)).filter((e) => e.identity === login && e.path === '/user/repos');
  expect(listing.map((e) => e.status)).toEqual([503, 200]);
  expect(browserGuard.apiCalls.filter((c) => c.path.startsWith('/api/github/repos'))).toHaveLength(2);
});

test('a failing model call shows the backend error code, and the next question works', async ({ page }) => {
  const login = 'e2e-listfail';
  await connectAndIndex(login, 'e2e-org/ledger-api');
  const aiSeq = await openaiSeq();
  await signIn(page, tokenFor(login));
  await openPage(page, 'Code Chat');
  await page.getByRole('textbox').fill('Please explode on LedgerService');
  await page.getByRole('button', { name: /send question/i }).click();
  await expect(page.getByText(/not answered/i)).toBeVisible({ timeout: 60_000 });
  await expect(page.getByText('LLM_UNAVAILABLE')).toBeVisible();

  await page.getByRole('textbox').fill('Where are ledger entries posted in LedgerService?');
  await page.getByRole('button', { name: /send question/i }).click();
  await expect(page.getByText(/model answer/i)).toBeVisible({ timeout: 60_000 });
  const calls = await openaiSince(aiSeq);
  expect(calls.some((c) => c.kind === 'rag-fail' && c.status === 500)).toBe(true);
  expect(calls.some((c) => c.kind === 'rag-grounded')).toBe(true);
});

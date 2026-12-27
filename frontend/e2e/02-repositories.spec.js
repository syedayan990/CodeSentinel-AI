import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 2: repository listing and connecting (GET /api/repos, GET /api/github/repos, POST /api/repos).
test('lists repositories and connects billing-worker from the GitHub picker', async ({ page, browserGuard }) => {
  const login = 'e2e-repos';
  const before = await inspect.db(login);
  const ghSeq = await githubSeq();
  await signIn(page, tokenFor(login));
  await openPage(page, 'Repositories');

  const list = page.getByRole('region', { name: /connected repositories/i });
  await expect(list.getByText(/no repositories yet/i)).toBeVisible();
  await page.getByRole('button', { name: /connect repository/i }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(/saved to your codesentinel account/i)).toBeVisible();
  await dialog.getByRole('option', { name: /e2e-org\/billing-worker/i }).click();
  await dialog.getByRole('button', { name: /connect billing-worker/i }).click();
  await expect(list.getByText('billing-worker')).toBeVisible();
  await expect(list.getByText(/not indexed yet/i)).toBeVisible();

  expect(browserGuard.apiCalls).toEqual(expect.arrayContaining([
    { method: 'GET', path: '/api/repos' },
    { method: 'GET', path: '/api/github/repos?page=1' },
    { method: 'POST', path: '/api/repos' },
  ]));
  const after = await inspect.db(login);
  expect(after.repos.length - before.repos.length).toBe(1);
  expect(after.repos.at(-1)).toMatchObject({ full_name: 'e2e-org/billing-worker', status: 'CONNECTED', last_indexed_sha: null });
  const gh = (await githubSince(ghSeq)).filter((e) => e.identity === login);
  expect(gh.map((e) => `${e.method} ${e.path}`)).toEqual(expect.arrayContaining(['GET /user/repos', 'GET /repos/e2e-org/billing-worker']));
  expect(gh.filter((e) => e.method !== 'GET')).toEqual([]);              // connecting never writes to GitHub
});

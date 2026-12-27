import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor, userIdFor } from './support/handoff.js';
import { api } from './support/api.js';
import { eventually, githubSeq, githubSince, inspect } from './support/inspection.js';
import { LEDGER_BASE_SHA } from './support/constants.js';

// Scenario 3: the real Redis queue and IndexingWorker index a repository; the UI polls the job it started.
test('indexes ledger-api through the Redis queue and worker while the page polls GET /api/index-jobs/{id}', async ({ page, browserGuard }) => {
  const login = 'e2e-index';
  await api(login, 'POST', '/api/repos', { fullName: 'e2e-org/ledger-api' });
  const before = await inspect.db(login);
  const [ghSeq, openaiBefore] = await Promise.all([githubSeq(), inspect.openai()]);

  await signIn(page, tokenFor(login));
  await openPage(page, 'Repositories');
  const list = page.getByRole('region', { name: /connected repositories/i });
  await list.getByRole('button', { name: /^index$/i }).click();
  await expect(page.getByText(/index job queued on codesentinel/i)).toBeVisible();
  await expect(list.getByText(/chunks/)).toBeVisible({ timeout: 120_000 });
  await expect(list.getByText('1ed6e70')).toBeVisible();                 // the commit from the real job
  await expect(list.getByRole('button', { name: /re-index/i })).toBeEnabled();

  expect(browserGuard.apiCalls.some((c) => c.method === 'POST' && /^\/api\/repos\/\d+\/index$/.test(c.path))).toBe(true);
  expect(browserGuard.apiCalls.filter((c) => c.path.startsWith('/api/index-jobs/')).length).toBeGreaterThan(0);

  const after = await inspect.db(login);
  expect(after.indexJobs.length - before.indexJobs.length).toBe(1);
  expect(after.indexJobs.at(-1)).toMatchObject({ status: 'DONE', mode: 'FULL', trigger_source: 'MANUAL', commit_sha: LEDGER_BASE_SHA });
  expect(after.repos[0]).toMatchObject({ status: 'READY', last_indexed_sha: LEDGER_BASE_SHA });
  expect(Number(after.indexContent[0].chunks)).toBeGreaterThan(0);
  expect(Number(after.indexContent[0].symbols)).toBeGreaterThan(0);

  const redis = await eventually(inspect.redis, (r) => !r.keys.some((k) => k.key.startsWith('queue:indexing') && k.size > 0), { what: 'queue drained' });
  expect(redis.keys.some((k) => k.key.startsWith('codesentinel:budget:') && k.key.includes(`u${userIdFor(login)}`))).toBe(true);
  const gh = (await githubSince(ghSeq)).filter((e) => e.identity === login).map((e) => e.path);
  expect(gh).toEqual(expect.arrayContaining(['/repos/e2e-org/ledger-api/commits/main', `/repos/e2e-org/ledger-api/git/trees/${LEDGER_BASE_SHA}`]));
  expect(gh.filter((p) => p.includes('/git/blobs/')).length).toBe(3);
  expect((await inspect.openai()).embeddingRequests).toBeGreaterThan(openaiBefore.embeddingRequests);
});

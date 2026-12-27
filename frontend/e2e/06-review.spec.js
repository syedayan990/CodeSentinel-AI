import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor, userIdFor } from './support/handoff.js';
import { connectAndIndex } from './support/api.js';
import { githubSeq, githubSince, inspect, openaiSeq, openaiSince } from './support/inspection.js';

// Scenario 6: PR review creation and polling (POST /api/agent/runs, GET /api/agent/runs/{id}); no cancel, no history.
test('starts a review of PR #12 and follows it to Completed', async ({ page, browserGuard }) => {
  const login = 'e2e-review';
  await connectAndIndex(login, 'e2e-org/ledger-api');
  const before = await inspect.db(login);
  const [ghSeq, aiSeq] = await Promise.all([githubSeq(), openaiSeq()]);

  await signIn(page, tokenFor(login));
  await openPage(page, 'PR Review');
  await page.getByLabel(/pull request/i).fill('12');
  await page.getByRole('button', { name: /start review/i }).click();
  const run = page.getByRole('region', { name: /review run/i });
  await expect(run.getByRole('button', { name: /cancel/i })).toHaveCount(0);
  await expect(run.getByText('Completed')).toBeVisible({ timeout: 120_000 });
  await expect(run.getByRole('list', { name: /review steps/i }).getByText('Read the pull request diff')).toBeVisible();
  await expect(page.getByText('Zero amounts are now accepted')).toBeVisible();

  expect(browserGuard.apiCalls).toContainEqual({ method: 'POST', path: '/api/agent/runs' });
  expect(browserGuard.apiCalls.filter((c) => c.method === 'GET' && c.path.startsWith('/api/agent/runs/')).length).toBeGreaterThan(0);

  const after = await inspect.db(login);
  const added = after.agentRuns.slice(before.agentRuns.length);
  expect(added).toHaveLength(1);
  expect(added[0]).toMatchObject({ run_kind: 'REVIEW', status: 'COMPLETED', pr_number: 12, has_result: true });
  expect(after.agentSteps.filter((s) => s.run_id === added[0].id).map((s) => `${s.tool}:${s.status}`)).toContain('getPrDiff:OK');
  const gh = (await githubSince(ghSeq)).filter((e) => e.identity === login);
  expect(gh.map((e) => e.path)).toEqual(expect.arrayContaining(['/repos/e2e-org/ledger-api/pulls/12', '/repos/e2e-org/ledger-api/pulls/12/files']));
  expect(gh.filter((e) => e.method !== 'GET')).toEqual([]);              // the reviewer only reads
  expect((await openaiSince(aiSeq)).filter((c) => c.kind === 'review').length).toBeGreaterThanOrEqual(2);
  const redis = await inspect.redis();
  expect(redis.keys.some((k) => k.key.startsWith('codesentinel:ratelimit:chat:') && k.key.includes(String(userIdFor(login))))).toBe(true);
});

import { test, expect, signIn, expectTokenNotPersisted } from './support/fixtures.js';
import { tokenFor, userIdFor } from './support/handoff.js';
import { githubSeq, githubSince, inspect } from './support/inspection.js';

// Scenario 1: test login through the real paste flow and GET /api/me.
test('signs in with a pasted test JWT; identity comes from GET /api/me; nothing is written or persisted', async ({ page, browserGuard }) => {
  const login = 'e2e-auth';
  const token = tokenFor(login);
  const [dbBefore, ghSeq, redisBefore] = await Promise.all([inspect.db(login), githubSeq(), inspect.redis()]);

  await signIn(page, token);
  await page.getByRole('button', { name: /account menu/i }).click();
  await expect(page.getByText(`@${login}`)).toBeVisible();
  await expect(page.getByText('Demo mode')).toHaveCount(0);

  expect(browserGuard.apiCalls).toContainEqual({ method: 'GET', path: '/api/me' });
  await expectTokenNotPersisted(page, token);

  const dbAfter = await inspect.db(login);
  expect(dbAfter.repos).toEqual(dbBefore.repos);
  expect(dbAfter.agentRuns).toEqual(dbBefore.agentRuns);
  expect(dbAfter.audit).toEqual(dbBefore.audit);
  expect(dbAfter.oauthTokenScopes).toHaveLength(1);                       // the fake token, stored encrypted
  const redisAfter = await inspect.redis();
  const mine = (snap) => snap.keys.filter((k) => k.key.includes(`u${userIdFor(login)}`) || k.key.includes(`:${userIdFor(login)}:`));
  expect(mine(redisAfter)).toEqual(mine(redisBefore));                    // /api/me touches no budget or rate key
  expect(await githubSince(ghSeq)).toEqual([]);                           // identity is read from PostgreSQL, not GitHub
});

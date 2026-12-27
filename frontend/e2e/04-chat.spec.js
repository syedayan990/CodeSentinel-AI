import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor, userIdFor } from './support/handoff.js';
import { connectAndIndex } from './support/api.js';
import { inspect, openaiSeq, openaiSince } from './support/inspection.js';
import { LEDGER_FILE } from './support/constants.js';

// Scenario 4: streaming chat, the authoritative done answer, citations, and no persistence of the transcript.
test('streams a grounded answer with a citation; nothing is stored in PostgreSQL', async ({ page, browserGuard }) => {
  const login = 'e2e-chat';
  await connectAndIndex(login, 'e2e-org/ledger-api');
  const [globalBefore, aiSeq] = await Promise.all([inspect.dbGlobal(), openaiSeq()]);

  await signIn(page, tokenFor(login));
  await openPage(page, 'Code Chat');
  await expect(page.getByText(/unsaved conversation/i)).toBeVisible();
  await page.getByRole('textbox').fill('Where are ledger entries posted in LedgerService?');
  await page.getByRole('button', { name: /send question/i }).click();

  await expect(page.getByText(/model answer/i)).toBeVisible();
  await expect(page.locator('.turn .prose')).toContainText('posts each entry in post');
  await expect(page.getByRole('button', { name: new RegExp(`source 1: ${LEDGER_FILE.replaceAll('/', '\\/')}`, 'i') })).toBeVisible();
  const evidence = page.getByRole('complementary', { name: /evidence/i });
  await expect(evidence.getByText(/grounded in 1 source/i)).toBeVisible();
  await expect(evidence.getByText('LedgerService.java')).toBeVisible();

  expect(browserGuard.apiCalls).toContainEqual({ method: 'POST', path: '/api/chat/stream' });
  expect((await inspect.dbGlobal()).counts).toEqual(globalBefore.counts);   // no chat history exists
  const calls = await openaiSince(aiSeq);
  expect(calls.filter((c) => c.kind === 'rag-grounded' && c.stream)).toHaveLength(1);
  const redis = await inspect.redis();
  const id = String(userIdFor(login));
  expect(redis.keys.some((k) => k.key.startsWith('codesentinel:ratelimit:chat:') && k.key.includes(id))).toBe(true);
  expect(redis.keys.some((k) => k.key.startsWith('codesentinel:budget:') && k.key.includes(`u${id}`))).toBe(true);
  expect(redis.keys.some((k) => k.key.startsWith('codesentinel:cache:answer:'))).toBe(false);   // answer cache is off
});

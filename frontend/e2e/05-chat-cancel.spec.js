import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { connectAndIndex } from './support/api.js';
import { eventually, inspect, openaiSeq, openaiSince } from './support/inspection.js';

// Scenario 5: Stop aborts the browser request; the backend cancels the provider call (the fake sees the disconnect).
test('Stop closes the stream and the server disconnects from the model provider', async ({ page }) => {
  const login = 'e2e-cancel';
  await connectAndIndex(login, 'e2e-org/ledger-api');
  const [globalBefore, aiSeq] = await Promise.all([inspect.dbGlobal(), openaiSeq()]);

  await signIn(page, tokenFor(login));
  await openPage(page, 'Code Chat');
  await page.getByRole('textbox').fill('Give me the slow LedgerService walkthrough');
  await page.getByRole('button', { name: /send question/i }).click();
  await expect(page.locator('.turn .prose')).toContainText('slow part 2', { timeout: 30_000 });
  await page.getByRole('button', { name: /^stop$/i }).click();
  await expect(page.getByText(/^stopped$/i)).toBeVisible();

  const calls = await eventually(() => openaiSince(aiSeq), (c) => c.some((x) => x.kind === 'rag-slow' && x.clientDisconnected), {
    timeout: 30_000,
    what: 'the provider stream to be disconnected by the backend',
  });
  expect(calls.filter((c) => c.kind === 'rag-slow')).toHaveLength(1);
  expect((await inspect.dbGlobal()).counts).toEqual(globalBefore.counts);
});

import { test, expect, openPage } from './support/fixtures.js';
import { inspect } from './support/inspection.js';

// Scenario 15: demo mode works without the backend and sends zero requests to it.
test('demo mode across every page and simulated action makes no backend request', async ({ page, browserGuard }) => {
  const [ghBefore, aiBefore, dbBefore] = await Promise.all([inspect.github(), inspect.openai(), inspect.dbGlobal()]);
  await page.goto('/#/login');
  await page.getByRole('button', { name: /explore with sample data/i }).click();
  await expect(page.getByText('Demo mode')).toBeVisible();

  await openPage(page, 'Repositories');
  await expect(page.getByText(/payments-gateway/).first()).toBeVisible();
  await openPage(page, 'Code Chat');
  await expect(page.getByText(/simulated answers/i)).toBeVisible();
  await page.getByRole('button', { name: /where is refundservice defined/i }).first().click();
  await expect(page.locator('.turn').first()).toBeVisible();
  await openPage(page, 'PR Review');
  await page.getByRole('button', { name: /start review/i }).click();
  await page.getByRole('button', { name: /cancel/i }).click();
  await openPage(page, 'Approvals');
  const detail = page.getByRole('region', { name: /^proposal$/i });
  const ack = detail.getByLabel(/accept these risks/i);
  if (await ack.count()) await ack.check();
  await detail.getByRole('button', { name: /^approve$/i }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(/this is a demo/i)).toBeVisible();
  await expect(dialog.getByText(/real action on github/i)).toHaveCount(0);
  await dialog.getByRole('button', { name: /^approve$/i }).click();
  await expect(page.getByText(/approved in this demo/i).first()).toBeVisible();
  await openPage(page, 'Observability');
  await openPage(page, 'Settings');
  await openPage(page, 'Overview');

  expect(browserGuard.apiCalls).toEqual([]);
  const [ghAfter, aiAfter, dbAfter] = await Promise.all([inspect.github(), inspect.openai(), inspect.dbGlobal()]);
  expect(ghAfter.entries.length).toBe(ghBefore.entries.length);
  expect(aiAfter.calls.length).toBe(aiBefore.calls.length);
  expect(dbAfter.counts).toEqual(dbBefore.counts);
});

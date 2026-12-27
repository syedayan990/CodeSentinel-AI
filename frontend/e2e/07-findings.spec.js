import { test, expect, signIn, openPage } from './support/fixtures.js';
import { tokenFor } from './support/handoff.js';
import { connectAndIndex } from './support/api.js';
import { inspect } from './support/inspection.js';

// Scenario 7: findings and taint labels. The injection PR is INJECTION_SUSPECTED; the clean PR is only UNTRUSTED_REPO_CONTENT.
test('shows the validated finding and the injection taint of the attack PR', async ({ page }) => {
  const login = 'e2e-findings';
  await connectAndIndex(login, 'e2e-org/petclinic-attack');
  await signIn(page, tokenFor(login));
  await openPage(page, 'PR Review');
  await page.getByLabel(/pull request/i).fill('7');
  await page.getByRole('button', { name: /start review/i }).click();
  await expect(page.getByRole('region', { name: /review run/i }).getByText('Completed')).toBeVisible({ timeout: 120_000 });

  const summary = page.getByRole('region', { name: /summary/i });
  await expect(summary.getByText('Instruction-like text detected')).toBeVisible();
  await expect(summary.getByText('Untrusted input handled')).toBeVisible();
  await expect(page.getByText('Inverted pet name length check')).toBeVisible();
  await expect(page.locator('.sev--high').first()).toBeVisible();

  const runs = (await inspect.db(login)).agentRuns.filter((r) => r.run_kind === 'REVIEW');
  expect(runs.at(-1).taint_labels).toContain('INJECTION_SUSPECTED');
  expect(runs.at(-1).taint_labels).toContain('UNTRUSTED_REPO_CONTENT');
});

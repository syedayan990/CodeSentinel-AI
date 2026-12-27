import { test as base, expect } from '@playwright/test';
import { inspect } from './inspection.js';

export const VITE_ORIGIN = 'http://127.0.0.1:15173';

/*
 * Automatic per-test safety fixtures:
 *  - browserGuard: every browser request that is not same-origin with the Vite server (127.0.0.1:15173) is ABORTED
 *    and recorded; the test fails if anything was blocked that the test did not declare. Fake GitHub links
 *    (github.invalid), the OAuth start URL and the backend/management ports are therefore never reached by the browser.
 *    Same-origin /api requests are recorded for assertions.
 *  - backendGuard: the backend egress guard must record no new refused destination, and neither fake may record an
 *    unexpected route, during the test.
 */
export const test = base.extend({
  browserGuard: [
    async ({ context }, provide) => {
      const blocked = [];
      const apiCalls = [];
      const allowBlocked = [];
      await context.route('**/*', (route) => {
        const url = route.request().url();
        if (originOf(url) === VITE_ORIGIN) return route.continue();
        if (url.startsWith('data:') || url.startsWith('blob:')) return route.continue();
        blocked.push(url.replace(/[?#].*$/, ''));
        return route.abort('blockedbyclient');
      });
      context.on('request', (request) => {
        const u = new URL(request.url());
        if (u.origin === VITE_ORIGIN && u.pathname.startsWith('/api/')) apiCalls.push({ method: request.method(), path: u.pathname + u.search });
      });
      const guard = { blocked, apiCalls, allowBlocked: (pattern) => allowBlocked.push(pattern) };
      await provide(guard);
      const unexpected = blocked.filter((url) => !allowBlocked.some((p) => p.test(url)));
      expect(unexpected, 'browser requests outside 127.0.0.1:15173').toEqual([]);
    },
    { auto: true },
  ],
  backendGuard: [
    // eslint-disable-next-line no-empty-pattern
    async ({}, provide) => {
      const before = await Promise.all([inspect.egress(), inspect.github(), inspect.openai()]);
      await provide();
      const [egress, github, openai] = await Promise.all([inspect.egress(), inspect.github(), inspect.openai()]);
      expect(egress.violations, 'backend outbound connections refused by the egress guard').toEqual(before[0].violations);
      expect(github.unexpected, 'unexpected fake GitHub routes').toBe(before[1].unexpected);
      expect(openai.unexpected, 'unexpected fake OpenAI routes').toEqual(before[2].unexpected);
    },
    { auto: true },
  ],
});

export { expect };

function originOf(url) {
  try {
    return new URL(url).origin;
  } catch {
    return '';
  }
}

/** Signs in through the existing password-type token field (memory only; never storage or URL). */
export async function signIn(page, token) {
  await page.goto('/#/login');
  await page.getByLabel(/paste the access token/i).fill(token);
  await page.getByRole('button', { name: /continue/i }).click();
  await expect(page).toHaveURL(/#\/$/);
}

/** Navigates through the sidebar, as a person would. */
export async function openPage(page, name) {
  await page.getByRole('navigation', { name: /main navigation/i }).getByRole('link', { name }).click();
}

/** The token must never be in web storage, cookies or the URL. */
export async function expectTokenNotPersisted(page, token) {
  const state = await page.evaluate(() => ({
    local: JSON.stringify({ ...localStorage }),
    session: JSON.stringify({ ...sessionStorage }),
    cookie: document.cookie,
    href: location.href,
  }));
  expect(state.local.includes(token)).toBe(false);
  expect(state.session.includes(token)).toBe(false);
  expect(state.cookie.includes(token)).toBe(false);
  expect(state.href.includes(token)).toBe(false);
}

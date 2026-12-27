import os from 'node:os';
import path from 'node:path';
import { defineConfig } from '@playwright/test';

/*
 * Browser E2E (Phase 1E-B1). Run ONLY through scripts/e2e/run-e2e.ps1, which creates the disposable PostgreSQL,
 * Redis, fakes and test-only backend first and passes the hand-off file path in CODESENTINEL_E2E_HANDOFF.
 *
 * Safety settings that must not be relaxed (e2e/global-setup.js re-checks them and refuses to start otherwise):
 *  - trace, video and HAR are OFF: they would capture the pasted JWT and Authorization headers
 *  - screenshots only on failure; the token field is a password input and is never revealed by the tests
 *  - one worker, the system Chrome (no browser download), Vite on 127.0.0.1:15173 with a strict port and
 *    never an existing server (5173 may be a developer's dev server)
 *  - Vite proxies only /api to the test backend on 127.0.0.1:18080; the management port (18081) and the
 *    inspection server are never proxied
 */

const runDir = process.env.CODESENTINEL_E2E_RUN_DIR || path.join(os.tmpdir(), 'cs-e2e-unset');
export const VITE_ORIGIN = 'http://127.0.0.1:15173';

export default defineConfig({
  testDir: './e2e',
  testMatch: '**/*.spec.js',
  globalSetup: './e2e/global-setup.js',
  outputDir: path.join(runDir, 'playwright-output'),
  workers: 1,
  fullyParallel: false,
  retries: 0,
  forbidOnly: true,
  timeout: 180_000,
  globalTimeout: 25 * 60_000,
  expect: { timeout: 20_000 },
  reporter: [['list'], ['json', { outputFile: path.join(runDir, 'playwright-report.json') }]],
  use: {
    baseURL: VITE_ORIGIN,
    channel: 'chrome',
    headless: true,
    trace: 'off',
    video: 'off',
    screenshot: 'only-on-failure',
    serviceWorkers: 'block',
    acceptDownloads: false,
    locale: 'en-US',
  },
  webServer: {
    command: 'node ./node_modules/vite/bin/vite.js --host 127.0.0.1 --port 15173 --strictPort',
    url: VITE_ORIGIN,
    reuseExistingServer: false,
    timeout: 60_000,
    stdout: 'ignore',
    stderr: 'pipe',
    env: {
      VITE_BACKEND_ORIGIN: 'http://127.0.0.1:18080',
      VITE_OAUTH_START_URL: 'http://127.0.0.1:18080/oauth2/authorization/github',
      // test harness only: the fake backend has no GitHub, so specs sign in by pasting a seeded token
      VITE_E2E_TOKEN_LOGIN: 'true',
    },
  },
});

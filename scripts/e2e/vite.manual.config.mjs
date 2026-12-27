// Manual exploration session only (start-manual.ps1). Reuses frontend/vite.config.js unchanged (plugins, /api-only
// proxy, no management proxy) and moves Vite's dependency cache into the session's run directory, so this second dev
// server (started with --bypass-lock) never writes to the cache of a developer's own dev server on 5173.
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import base from '../../frontend/vite.config.js';

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../frontend');
const runDir = process.env.CODESENTINEL_E2E_RUN_DIR;
if (!runDir || !/cs-e2e-\d{8}-\d{6}-[a-f0-9]{6}$/.test(runDir)) {
  throw new Error('vite.manual.config.mjs: CODESENTINEL_E2E_RUN_DIR must be the manual session run directory');
}

export default (env) => {
  const config = typeof base === 'function' ? base(env) : base;
  return { ...config, root: frontend, cacheDir: path.join(runDir, 'vite-cache') };
};

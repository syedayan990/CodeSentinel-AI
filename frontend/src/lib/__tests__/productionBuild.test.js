import { describe, expect, it } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';
import { OAUTH_START_URL, oauthStartUrl, resolveBackendUrl } from '../links';

/** Phase L2: the production build talks to its own origin only; the dev workflow is unchanged. */

const root = process.cwd();

describe('same-origin production URLs', () => {
  it('a production build starts GitHub sign-in on its own origin; dev keeps the backend port; an env value wins', () => {
    expect(oauthStartUrl({ DEV: false })).toBe('/oauth2/authorization/github');
    expect(oauthStartUrl({ DEV: true })).toBe('http://localhost:8080/oauth2/authorization/github');
    expect(oauthStartUrl({ DEV: false, VITE_OAUTH_START_URL: 'https://cs.example.com/oauth2/authorization/github' }))
      .toBe('https://cs.example.com/oauth2/authorization/github');
    expect(OAUTH_START_URL).toBe('http://localhost:8080/oauth2/authorization/github'); // tests run in dev mode
  });

  it('the scope-upgrade link works relatively in production (resolved against the page origin)', () => {
    expect(resolveBackendUrl('/oauth2/authorization/github?scope_upgrade=repo', '/oauth2/authorization/github',
      'https://codesentinel.example.com')).toBe('https://codesentinel.example.com/oauth2/authorization/github?scope_upgrade=repo');
    expect(resolveBackendUrl('//evil.example/x', '/oauth2/authorization/github', 'https://codesentinel.example.com')).toBeNull();
    expect(resolveBackendUrl('javascript:alert(1)', '/oauth2/authorization/github', 'https://codesentinel.example.com')).toBeNull();
  });

  it('API calls are relative and the build uses relative asset URLs; only /api is proxied in dev', () => {
    for (const f of ['src/services/apiClient.js', 'src/services/chatStream.js', 'src/services/authSession.js', 'src/services/codesentinelApi.js']) {
      const code = fs.readFileSync(path.join(root, f), 'utf8');
      expect(code, f).not.toMatch(/https?:\/\/[^'"`\s]+\/api\//);
    }
    const vite = fs.readFileSync(path.join(root, 'vite.config.js'), 'utf8');
    expect(vite).toContain("base: './'");
    expect(vite).toContain("'/api': { target: backend, changeOrigin: true }");
  });

  it('a built index.html (when dist/ exists) loads relative assets and the bundle has no localhost URL', () => {
    const index = path.join(root, 'dist', 'index.html');
    if (!fs.existsSync(index)) return; // checked again after `npm run build`
    const html = fs.readFileSync(index, 'utf8');
    expect(html).toMatch(/src="\.\/assets\/index-[\w-]+\.js"/);
    expect(html).not.toMatch(/<script>(?!<)/);                            // no inline script
    for (const f of fs.readdirSync(path.join(root, 'dist', 'assets')).filter((n) => n.endsWith('.js'))) {
      expect(fs.readFileSync(path.join(root, 'dist', 'assets', f), 'utf8'), f).not.toContain('localhost:8080');
    }
  });
});

import { describe, expect, it } from 'vitest';
import { cleanup, screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import fs from 'node:fs';
import path from 'node:path';
import { server } from '../test/server';
import { ME, makeJwt, repo } from '../test/fixtures';
import { frame, sseResponse } from '../test/sse';
import { renderApp, signIn } from '../test/renderApp';
import { clearAccessToken } from '../services/session';

/**
 * Phase L: proofs for three behaviours that were already in place (items 1, 2 and 4 of the audit).
 */

const NOT_FOUND_MESSAGE = "This question is not about this repository, or the indexed code has nothing on it. Ask about this repository's code, structure or configuration.";
const META = { requestId: 'r-1', excerptsSent: 0, vectorHits: 0, keywordHits: 0, bestDistance: 0.9 };

function workspace() {
  server.use(
    http.get('/api/repos', () => HttpResponse.json([repo()])),
    http.get('/api/approvals', () => HttpResponse.json([])),
  );
}

async function ask(user, question) {
  const box = await screen.findByRole('textbox');
  await user.click(box);
  await user.type(box, question);
  await user.click(screen.getByRole('button', { name: /send question/i }));
}

describe('item 1: "no model was called" only for the not-found gate', () => {
  it('the gate answer says no model was called; a cache answer without sources does not', async () => {
    workspace();
    let n = 0;
    server.use(
      http.post('/api/chat/stream', () => {
        n += 1;
        return sseResponse([
          frame('meta', META),
          frame('done', n === 1
            ? { found: false, grounded: false, citations: [], usage: null, model: null, latencyMs: 20, answer: NOT_FOUND_MESSAGE, answeredBy: 'not_found_gate' }
            : { found: false, grounded: false, citations: [], usage: null, model: null, latencyMs: 9, answer: NOT_FOUND_MESSAGE, answeredBy: 'cache' }),
        ]);
      }),
    );
    const { user } = await signIn({ route: '/chat' });
    const evidence = screen.getByRole('complementary', { name: /evidence/i });

    await ask(user, 'How is the Kafka consumer configured?');
    expect(await within(evidence).findByText(/so no model was called and nothing is cited/i)).toBeInTheDocument();

    await ask(user, 'And the scheduler?');
    await waitFor(() => expect(n).toBe(2));
    await waitFor(() => expect(within(evidence).queryByText(/no model was called/i)).not.toBeInTheDocument());
    expect(within(evidence).getByText(/nothing in the indexed code answers this question/i)).toBeInTheDocument();
  });
});

describe('item 2: a reload keeps the session and the chat', () => {
  it('after a reload the session is restored from the refresh cookie and the chat comes back', async () => {
    workspace();
    server.use(
      http.post('/api/chat/stream', () => sseResponse([
        frame('meta', { ...META, excerptsSent: 1 }),
        frame('done', { found: true, grounded: true, citations: [], usage: null, model: 'gpt-test-mini', latencyMs: 30,
          answer: 'Ledger entries are posted by LedgerService.', answeredBy: 'llm' }),
      ])),
    );
    const { user } = await signIn({ route: '/chat' });
    await ask(user, 'Where are ledger entries posted?');
    expect(await screen.findByText('Ledger entries are posted by LedgerService.')).toBeInTheDocument();

    // "reload": the page is gone and the in-memory token with it; only the cookie (and sessionStorage) remain
    cleanup();
    clearAccessToken();
    workspace();
    server.use(
      http.post('/api/auth/refresh', () => HttpResponse.json({ accessToken: makeJwt(), tokenType: 'Bearer', expiresIn: 900 })),
      http.get('/api/me', () => HttpResponse.json(ME)),
    );
    renderApp('/chat');

    expect(await screen.findByText('Ledger entries are posted by LedgerService.')).toBeInTheDocument();
    expect(screen.getByText('Where are ledger entries posted?')).toBeInTheDocument();
    expect(window.location.hash).toBe('#/chat');
  });
});

describe('item 4: the token-paste code is not part of the production bundle', () => {
  const root = process.cwd();
  const read = (p) => fs.readFileSync(path.join(root, p), 'utf8');

  it('session.js has no token parser and AuthContext loads it only behind the E2E flag', () => {
    expect(read('src/services/session.js')).not.toMatch(/extractToken/);
    const auth = read('src/context/AuthContext.jsx');
    expect(auth).not.toMatch(/^import .*e2eTokenLogin/m);                         // never a static import
    const guard = auth.indexOf("import.meta.env.VITE_E2E_TOKEN_LOGIN !== 'true'");
    const load = auth.indexOf("await import('../services/e2eTokenLogin')");
    expect(guard).toBeGreaterThan(-1);
    expect(load).toBeGreaterThan(guard);
  });

  it('a built bundle (when dist/ exists) contains neither the parser nor its texts', () => {
    const assets = path.join(root, 'dist', 'assets');
    if (!fs.existsSync(assets)) return;                                         // checked again after `npm run build`
    const js = fs.readdirSync(assets).filter((f) => f.endsWith('.js'));
    expect(js.length).toBeGreaterThan(0);
    for (const f of js) {
      const code = fs.readFileSync(path.join(assets, f), 'utf8');
      expect(code, f).not.toContain('Paste the accessToken value');
      expect(code, f).not.toContain('whole JSON body the OAuth');
      expect(code, f).not.toContain('e2eTokenLogin');
    }
  });
});

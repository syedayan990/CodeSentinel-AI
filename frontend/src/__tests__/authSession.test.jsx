import { describe, expect, it } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../test/server';
import { fetchCalls } from '../test/setup';
import { ME, makeJwt, problem, repo } from '../test/fixtures';
import { navigate, renderApp, signIn } from '../test/renderApp';
import { getAccessToken } from '../services/session';
import { refreshAccessToken } from '../services/authSession';
import { saveChatTranscripts } from '../lib/chatTranscripts';

/** Phase K1: sessions that survive a reload, silent refresh, sign-out. The refresh cookie itself is the browser's. */

const refreshCalls = () => fetchCalls.filter((c) => c.url === '/api/auth/refresh' && c.method === 'POST');

function quietWorkspace(repos = []) {
  server.use(
    http.get('/api/repos', () => HttpResponse.json(repos)),
    http.get('/api/approvals', () => HttpResponse.json([])),
  );
}

describe('session restore after a reload', () => {
  it('restores the session with one refresh call, without going to GitHub', async () => {
    quietWorkspace();
    const token = makeJwt();
    server.use(
      http.post('/api/auth/refresh', ({ request }) => {
        expect(request.headers.get('X-CodeSentinel-Refresh')).toBe('1');
        return HttpResponse.json({ accessToken: token, tokenType: 'Bearer', expiresIn: 900 });
      }),
      http.get('/api/me', () => HttpResponse.json(ME)),
    );
    renderApp('/');
    expect(await screen.findByRole('button', { name: /account menu for/i })).toBeInTheDocument();
    expect(window.location.hash).toBe('#/');
    expect(getAccessToken()).toBe(token);
    expect(refreshCalls()).toHaveLength(1);
    expect(fetchCalls.some((c) => c.url === '/api/auth/exchange')).toBe(false);
  });

  it('without a session cookie the sign-in page is shown', async () => {
    renderApp('/');
    await waitFor(() => expect(window.location.hash).toBe('#/login'));
    expect(await screen.findByRole('link', { name: /continue with github/i })).toBeInTheDocument();
    expect(getAccessToken()).toBeNull();
  });

  it('a restored session on the sign-in page opens the app', async () => {
    quietWorkspace();
    server.use(
      http.post('/api/auth/refresh', () => HttpResponse.json({ accessToken: makeJwt(), tokenType: 'Bearer', expiresIn: 900 })),
      http.get('/api/me', () => HttpResponse.json(ME)),
    );
    renderApp('/login');
    await waitFor(() => expect(window.location.hash).toBe('#/'));
  });
});

describe('401 -> one silent refresh -> retry', () => {
  it('retries the failed request once with the new token', async () => {
    const first = makeJwt();
    const second = makeJwt({ expInSeconds: 600 });
    const seen = [];
    server.use(
      http.get('/api/approvals', () => HttpResponse.json([])),
      http.get('/api/repos', ({ request }) => {
        const auth = request.headers.get('Authorization');
        seen.push(auth);
        return auth === `Bearer ${second}`
          ? HttpResponse.json([repo()])
          : HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Authentication token is invalid.'), { status: 401 });
      }),
      http.post('/api/auth/refresh', () => HttpResponse.json({ accessToken: second, tokenType: 'Bearer', expiresIn: 600 })),
    );
    const { user } = await signIn({ token: first, route: '/' });
    await navigate(user, '/repositories');
    expect(await screen.findByText('ledger-api')).toBeInTheDocument();
    expect(seen).toContain(`Bearer ${first}`);
    expect(seen.at(-1)).toBe(`Bearer ${second}`);
    expect(getAccessToken()).toBe(second);
    expect(window.location.hash).toBe('#/repositories');
  });

  it('a failed refresh ends the session on the sign-in page, never in a loop', async () => {
    server.use(
      http.get('/api/repos', () => HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Authentication token is invalid.'), { status: 401 })),
      http.get('/api/approvals', () => HttpResponse.json([])),
    );
    await signIn({ me: ME });
    await waitFor(() => expect(window.location.hash).toBe('#/login'));
    expect(await screen.findByText(/no longer accepts this session/i)).toBeInTheDocument();
    expect(getAccessToken()).toBeNull();
    expect(refreshCalls().length).toBeLessThanOrEqual(2);
  });

  it('concurrent callers share one refresh request (single-flight)', async () => {
    let calls = 0;
    server.use(
      http.post('/api/auth/refresh', async () => {
        calls += 1;
        await new Promise((r) => setTimeout(r, 20));
        return HttpResponse.json({ accessToken: makeJwt(), tokenType: 'Bearer', expiresIn: 900 });
      }),
    );
    const [a, b, c] = await Promise.all([refreshAccessToken(), refreshAccessToken(), refreshAccessToken()]);
    expect(calls).toBe(1);
    expect(a).toBe(b);
    expect(b).toBe(c);
  });
});

describe('sign out', () => {
  it('calls logout, forgets the token and the saved chats, and lands on the sign-in page', async () => {
    quietWorkspace();
    const logout = [];
    server.use(
      http.post('/api/auth/logout', ({ request }) => {
        logout.push(request.headers.get('X-CodeSentinel-Refresh'));
        return new HttpResponse(null, { status: 204 });
      }),
    );
    const { user } = await signIn();
    saveChatTranscripts(ME.id, { 11: [{ question: 'Q?', status: 'done', text: 'A' }] });

    await user.click(await screen.findByRole('button', { name: /account menu for/i }));
    await user.click(screen.getByRole('menuitem', { name: /sign out/i }));

    await waitFor(() => expect(window.location.hash).toBe('#/login'));
    await waitFor(() => expect(logout).toEqual(['1']));
    expect(getAccessToken()).toBeNull();
    expect(sessionStorage.getItem(`codesentinel.chat.v1.${ME.id}`)).toBeNull();
  });
});

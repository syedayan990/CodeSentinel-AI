import {describe, expect, it} from 'vitest';
import {screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {fetchCalls} from '../test/setup';
import {ME, makeJwt, problem} from '../test/fixtures';
import {renderApp, signIn} from '../test/renderApp';
import {getAccessToken} from '../services/session';
import {OAUTH_START_URL} from '../lib/links';

function quietWorkspace() {
    server.use(
        http.get('/api/repos', () => HttpResponse.json([])),
        http.get('/api/approvals', () => HttpResponse.json([])),
    );
}

describe('sign-in page (GitHub OAuth, no token pasting)', () => {
    it('offers Continue with GitHub as a same-tab link and has no token field', async () => {
        renderApp('/login');
        const link = await screen.findByRole('link', {name: /continue with github/i});
        expect(link).toHaveAttribute('href', OAUTH_START_URL);
        expect(link).not.toHaveAttribute('target');
        expect(screen.queryByLabelText(/access token/i)).not.toBeInTheDocument();
        expect(screen.queryByText(/jwt|accessToken|paste/i)).not.toBeInTheDocument();
        expect(screen.queryByRole('button', {name: /^continue$/i})).not.toBeInTheDocument();
        // Phase K: the only request is the one session-restore refresh (answered 401: no session cookie)
        expect(fetchCalls.filter((c) => c.url !== '/api/auth/refresh')).toHaveLength(0);
        expect(fetchCalls.filter((c) => c.url === '/api/auth/refresh')).toHaveLength(1);
    });

    it('explains a cancelled GitHub sign-in from the fixed error code', async () => {
        renderApp('/login?error=github_access_denied');
        expect(await screen.findByRole('alert')).toHaveTextContent(/sign-in was cancelled/i);
    });

    it('shows a generic message for any other error code, never the raw value', async () => {
        renderApp('/login?error=%3Cscript%3Ealert(1)%3C%2Fscript%3E');
        const alert = await screen.findByRole('alert');
        expect(alert).toHaveTextContent(/could not be completed/i);
        expect(alert).not.toHaveTextContent(/script/i);
    });
});

describe('GitHub sign-in hand-off (#/auth/callback -> POST /api/auth/exchange)', () => {
    it('redeems the hand-off once, loads the identity, and keeps the JWT in memory only', async () => {
        quietWorkspace();
        const {user, token, exchange} = await signIn();
        expect(exchange).toEqual([{header: '1', authorization: null}]); // once, with the app header, no bearer
        expect(fetchCalls.find((c) => c.url === '/api/me')).toBeTruthy();
        await user.click(await screen.findByRole('button', {name: /octo developer|@octo-dev|account/i}));
        expect(await screen.findAllByText(/octo-dev/)).not.toHaveLength(0);
        expect(getAccessToken()).toBe(token);
        expect(window.location.href).not.toContain(token);
        expect(JSON.stringify({...localStorage})).not.toContain(token);
        expect(JSON.stringify({...sessionStorage})).not.toContain(token);
        expect(document.cookie).not.toContain(token);
    });

    it('an expired or already-used hand-off returns to sign-in with the backend message', async () => {
        server.use(
            http.post('/api/auth/exchange', () =>
                HttpResponse.json(problem(401, 'LOGIN_HANDOFF_INVALID', 'This sign-in link has expired or was already used. Continue with GitHub again.'), {
                    status: 401,
                }),
            ),
        );
        renderApp('/auth/callback');
        await waitFor(() => expect(window.location.hash).toBe('#/login'));
        expect(await screen.findByRole('alert')).toHaveTextContent(/expired or was already used/i);
        expect(screen.getByRole('link', {name: /continue with github/i})).toBeInTheDocument();
        expect(getAccessToken()).toBeNull();
        expect(fetchCalls.filter((c) => c.url === '/api/auth/exchange')).toHaveLength(1);
    });

    it('refuses an already-expired session without calling GET /api/me', async () => {
        server.use(http.post('/api/auth/exchange', () => HttpResponse.json({
            accessToken: makeJwt({expInSeconds: -10}),
            tokenType: 'Bearer',
            expiresIn: 0
        })));
        renderApp('/auth/callback');
        await waitFor(() => expect(window.location.hash).toBe('#/login'));
        expect(await screen.findByRole('alert')).toHaveTextContent(/already expired/i);
        expect(fetchCalls.find((c) => c.url === '/api/me')).toBeUndefined();
        expect(getAccessToken()).toBeNull();
    });

    it('shows the backend message when GET /api/me refuses the new session, and stays signed out', async () => {
        server.use(
            http.post('/api/auth/exchange', () => HttpResponse.json({
                accessToken: makeJwt(),
                tokenType: 'Bearer',
                expiresIn: 900
            })),
            http.get('/api/me', () => HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Authentication token is invalid.'), {status: 401})),
        );
        renderApp('/auth/callback');
        await waitFor(() => expect(window.location.hash).toBe('#/login'));
        expect(await screen.findByRole('alert')).toHaveTextContent(/authentication token is invalid/i);
        expect(getAccessToken()).toBeNull();
    });

    it('a response without a token is not a session', async () => {
        server.use(http.post('/api/auth/exchange', () => HttpResponse.json({tokenType: 'Bearer'})));
        renderApp('/auth/callback');
        await waitFor(() => expect(window.location.hash).toBe('#/login'));
        expect(await screen.findByRole('alert')).toHaveTextContent(/did not return a session/i);
        expect(getAccessToken()).toBeNull();
    });
});

describe('session lifetime', () => {
    it('ends the session on any later 401 and returns to sign-in with a notice', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Authentication token is invalid.'), {status: 401})),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        await signIn({me: ME});
        await waitFor(() => expect(window.location.hash).toBe('#/login'));
        expect(await screen.findByText(/no longer accepts this session/i)).toBeInTheDocument();
        expect(getAccessToken()).toBeNull();
    });

    it('ends the session when the token expires and the silent refresh fails', async () => {
        // Phase K: a minute before expiry the token is refreshed silently; the default test server has no session
        // cookie, so that refresh fails and the session ends with the same notice as before (was: no refresh existed)
        quietWorkspace();
        server.use(
            http.post('/api/auth/exchange', () => HttpResponse.json({accessToken: makeJwt({expInSeconds: 2}), tokenType: 'Bearer', expiresIn: 2})),
            http.get('/api/me', () => HttpResponse.json(ME)),
        );
        renderApp('/auth/callback');
        await waitFor(() => expect(window.location.hash).toBe('#/login'), {timeout: 5000});
        const status = await screen.findByRole('status');
        expect(within(status).getByText(/your session expired/i)).toBeInTheDocument();
        expect(getAccessToken()).toBeNull();
    });
});

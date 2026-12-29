import { describe, expect, it, vi } from 'vitest';
import { http, HttpResponse } from 'msw';
import { server } from '../../test/server';
import { fetchCalls } from '../../test/setup';
import { ApiError, apiRequest } from '../apiClient';
import { onUnauthorized, setAccessToken } from '../session';
import { problem } from '../../test/fixtures';

describe('apiClient', () => {
  it('sends the in-memory JWT only as a Bearer header, never in the URL', async () => {
    let seen = null;
    server.use(
      http.get('/api/repos', ({ request }) => {
        seen = { auth: request.headers.get('Authorization'), url: request.url };
        return HttpResponse.json([]);
      }),
    );
    setAccessToken('header.payload.sig');
    await apiRequest('/api/repos');
    expect(seen.auth).toBe('Bearer header.payload.sig');
    expect(seen.url).not.toContain('header.payload.sig');
  });

  it('refuses to call the API without a session and makes no request', async () => {
    await expect(apiRequest('/api/repos')).rejects.toMatchObject({ status: 401, code: 'NO_SESSION' });
    expect(fetchCalls).toHaveLength(0);
  });

  it('keeps every ProblemDetail member, including endpoint-specific ones', async () => {
    server.use(
      http.post('/api/approvals/a', () =>
        HttpResponse.json(
          problem(409, 'RISK_ACKNOWLEDGEMENT_REQUIRED', 'Acknowledge first.', { taintLabels: ['INJECTION_SUSPECTED'], riskFlags: ['EXTERNAL_LINK', 'MENTION'], extraHint: 'kept' }),
          { status: 409 },
        ),
      ),
      http.post('/api/approvals/b', () =>
        HttpResponse.json(problem(409, 'SCOPE_UPGRADE_REQUIRED', 'Needs scope.', { requiredScope: 'public_repo', upgradeUrl: 'http://localhost:8080/oauth2/authorization/github?scope_upgrade=public_repo' }), {
          status: 409,
        }),
      ),
      http.post('/api/repos', () => HttpResponse.json(problem(400, 'VALIDATION_FAILED', 'Invalid.', { errors: { fullName: 'must match' } }), { status: 400 })),
    );
    setAccessToken('t.t.t');

    const risk = await apiRequest('/api/approvals/a', { method: 'POST', body: {} }).catch((e) => e);
    expect(risk).toBeInstanceOf(ApiError);
    expect(risk).toMatchObject({ status: 409, code: 'RISK_ACKNOWLEDGEMENT_REQUIRED', message: 'Acknowledge first.' });
    expect(risk.taintLabels).toEqual(['INJECTION_SUSPECTED']);
    expect(risk.riskFlags).toEqual(['EXTERNAL_LINK', 'MENTION']);
    expect(risk.problem.extraHint).toBe('kept');

    const scope = await apiRequest('/api/approvals/b', { method: 'POST', body: {} }).catch((e) => e);
    expect(scope.requiredScope).toBe('public_repo');
    expect(scope.upgradeUrl).toContain('scope_upgrade=public_repo');

    const invalid = await apiRequest('/api/repos', { method: 'POST', body: { fullName: 'x' } }).catch((e) => e);
    expect(invalid.fieldErrors).toEqual({ fullName: 'must match' });
  });

  it('reads retryAfterSeconds from the body, or from Retry-After when the body has none', async () => {
    server.use(
      http.post('/api/chat', () => HttpResponse.json(problem(429, 'RATE_LIMITED', 'Slow down.', { retryAfterSeconds: 12 }), { status: 429 })),
      http.get('/api/repos', () => new HttpResponse('busy', { status: 429, headers: { 'Retry-After': '30' } })),
    );
    setAccessToken('t.t.t');
    await expect(apiRequest('/api/chat', { method: 'POST', body: {} })).rejects.toMatchObject({ retryAfterSeconds: 12, code: 'RATE_LIMITED' });
    await expect(apiRequest('/api/repos')).rejects.toMatchObject({ retryAfterSeconds: 30, code: 'HTTP_429', status: 429 });
  });

  it('leaves retryAfterSeconds unknown when neither the body nor a Retry-After header gives one', async () => {
    // not 0 (Number(null)), which would show "Try again in 0 s." under errors such as 422 ANSWER_TOO_LONG
    server.use(
      http.post('/api/chat', () => HttpResponse.json(problem(422, 'ANSWER_TOO_LONG', 'The answer was too long.'), { status: 422 })),
      http.get('/api/repos', () => new HttpResponse('busy', { status: 503, headers: { 'Retry-After': '' } })),
    );
    setAccessToken('t.t.t');
    await expect(apiRequest('/api/chat', { method: 'POST', body: {} }))
      .rejects.toMatchObject({ retryAfterSeconds: null, code: 'ANSWER_TOO_LONG', message: 'The answer was too long.' });
    await expect(apiRequest('/api/repos')).rejects.toMatchObject({ retryAfterSeconds: null, status: 503 });
  });

  it('reports a 401 for the current token so the session can end, but ignores a stale token', async () => {
    const listener = vi.fn();
    const off = onUnauthorized(listener);
    let releaseFirst;
    server.use(
      http.get('/api/me', async ({ request }) => {
        if (request.headers.get('Authorization') === 'Bearer old.old.old') await new Promise((r) => (releaseFirst = r));
        return HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Bad token.'), { status: 401 });
      }),
    );
    setAccessToken('old.old.old');
    const stale = apiRequest('/api/me').catch((e) => e);
    await vi.waitFor(() => expect(releaseFirst).toBeTypeOf('function'));
    setAccessToken('new.new.new'); // signed in again before the old request answered
    releaseFirst();
    expect((await stale).status).toBe(401);
    expect(listener).not.toHaveBeenCalled();

    await expect(apiRequest('/api/me')).rejects.toMatchObject({ status: 401, code: 'INVALID_TOKEN' });
    expect(listener).toHaveBeenCalledTimes(1);
    off();
  });

  it('turns network failures and non-JSON success bodies into typed errors', async () => {
    server.use(
      http.get('/api/repos', () => HttpResponse.error()),
      http.get('/api/me', () => new HttpResponse('<html>proxy</html>', { status: 200, headers: { 'Content-Type': 'text/html' } })),
    );
    setAccessToken('t.t.t');
    await expect(apiRequest('/api/repos')).rejects.toMatchObject({ status: 0, code: 'NETWORK_ERROR' });
    await expect(apiRequest('/api/me')).rejects.toMatchObject({ code: 'UNEXPECTED_RESPONSE' });
  });

  it('lets an abort propagate as AbortError instead of a network error', async () => {
    server.use(http.get('/api/repos', async () => new Promise(() => {})));
    setAccessToken('t.t.t');
    const controller = new AbortController();
    const pending = apiRequest('/api/repos', { signal: controller.signal });
    controller.abort();
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
  });
});

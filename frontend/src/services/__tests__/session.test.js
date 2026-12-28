import { describe, expect, it, vi } from 'vitest';
import { clearAccessToken, getAccessToken, onUnauthorized, readTokenClaims, reportUnauthorized, setAccessToken } from '../session';
import { extractToken } from '../e2eTokenLogin'; // Phase K: moved out of session.js (E2E-only module)
import { makeJwt } from '../../test/fixtures';

describe('session (memory-only token)', () => {
  it('keeps the token in memory and never writes browser storage, cookies or the URL', () => {
    const setItem = vi.spyOn(Storage.prototype, 'setItem');
    const before = { href: window.location.href, cookie: document.cookie };
    const token = makeJwt();
    setAccessToken(token);
    expect(getAccessToken()).toBe(token);
    expect(setItem).not.toHaveBeenCalled();
    expect(document.cookie).toBe(before.cookie);
    expect(window.location.href).toBe(before.href);
    expect(JSON.stringify({ ...localStorage })).not.toContain(token);
    expect(JSON.stringify({ ...sessionStorage })).not.toContain(token);
    clearAccessToken();
    expect(getAccessToken()).toBeNull();
  });

  it('extracts the token from a bare JWT, a Bearer value or the OAuth success JSON', () => {
    const token = makeJwt();
    expect(extractToken(token)).toBe(token);
    expect(extractToken(`Bearer ${token}`)).toBe(token);
    expect(extractToken(JSON.stringify({ accessToken: token, tokenType: 'Bearer', expiresIn: 900 }))).toBe(token);
    expect(extractToken('not a token')).toBeNull();
    expect(extractToken('{"accessToken": 5}')).toBeNull();
    expect(extractToken('')).toBeNull();
  });

  it('reads expiry for display without trusting the token', () => {
    const claims = readTokenClaims(makeJwt({ sub: '9', expInSeconds: 60 }));
    expect(claims.subject).toBe('9');
    expect(claims.expiresAt.getTime()).toBeGreaterThan(Date.now());
    expect(readTokenClaims('garbage')).toBeNull();
  });

  it('only reports a 401 for the token that is currently held', () => {
    const fn = vi.fn();
    const off = onUnauthorized(fn);
    setAccessToken('a.a.a');
    reportUnauthorized('b.b.b');
    reportUnauthorized(null);
    expect(fn).not.toHaveBeenCalled();
    reportUnauthorized('a.a.a');
    expect(fn).toHaveBeenCalledTimes(1);
    off();
  });
});

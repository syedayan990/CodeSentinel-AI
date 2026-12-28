import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { exchangeLoginHandoff, getMe } from '../services/codesentinelApi';
import { clearAccessToken, onAccessTokenChange, onUnauthorized, readTokenClaims, setAccessToken } from '../services/session';
import { logoutSession, refreshAccessToken } from '../services/authSession';
import { clearChatTranscripts } from '../lib/chatTranscripts';
import { DEMO_IDENTITY } from '../data/demoIdentity';

/** Refresh this long before the access token expires (Phase K silent refresh). */
const REFRESH_AHEAD_MS = 60_000;

/** The first render: restore the session from the HttpOnly refresh cookie, except on the GitHub callback route. */
function initialMode() {
  if (typeof window !== 'undefined' && window.location.hash.startsWith('#/auth/callback')) return 'signed-out';
  return 'restoring';
}

/*
 * Two ways into the app:
 *  - 'session': you pressed "Continue with GitHub". After GitHub, the backend sends the browser to
 *    #/auth/callback with a single-use HttpOnly cookie, which is exchanged (POST /api/auth/exchange)
 *    for the CodeSentinel JWT. Your identity comes from GET /api/me, nothing else. All data comes
 *    from the API. (Pasting a token exists only for the E2E test harness, behind VITE_E2E_TOKEN_LOGIN.)
 *  - 'demo': no backend involved. A clearly-labelled demo identity and sample data.
 *
 * The JWT lives only in services/session.js memory. Phase K: the session itself lives in an HttpOnly refresh cookie.
 * On load ('restoring') one refresh restores it without GitHub; a minute before the access token expires it is
 * refreshed silently; a 401 gets one refresh and a retry (services/authSession.js). Only when a refresh fails does the
 * session end, with a short notice. Signing out calls POST /api/auth/logout (the server revokes the session).
 *
 * `sessionKey` changes on every sign-in, demo entry and sign-out. The data providers are keyed on
 * it, so nothing from one session (or from demo mode) can leak into the next.
 *
 * Profile states for the header: idle -> loading -> ready | error.
 */

const AuthContext = createContext(null);

export function AuthProvider({ children }) {
  const [mode, setMode] = useState(initialMode); // 'restoring' | 'signed-out' | 'demo' | 'session'
  const [profile, setProfile] = useState(null);
  const [profileStatus, setProfileStatus] = useState('idle');
  const [profileError, setProfileError] = useState(null);
  const [expiresAt, setExpiresAt] = useState(null);
  const [sessionNotice, setSessionNotice] = useState(null);
  const [sessionKey, setSessionKey] = useState(0);
  const inflight = useRef(null);
  const modeRef = useRef(mode);
  // true while a new session loads its profile: a refused profile is reported by the sign-in flow itself
  const starting = useRef(false);

  useEffect(() => {
    modeRef.current = mode;
  }, [mode]);

  const loadProfile = useCallback(async () => {
    inflight.current?.abort();
    const controller = new AbortController();
    inflight.current = controller;
    setProfileStatus('loading');
    setProfileError(null);
    try {
      const me = await getMe({ signal: controller.signal });
      setProfile(me);
      setProfileStatus('ready');
      return { ok: true };
    } catch (error) {
      if (error.name === 'AbortError') return { ok: false };
      setProfileStatus('error');
      setProfileError({ code: error.code, status: error.status, message: error.message });
      return { ok: false, error };
    }
  }, []);

  const reset = useCallback((nextMode, notice = null) => {
    inflight.current?.abort();
    clearAccessToken();
    setProfile(null);
    setProfileStatus('idle');
    setProfileError(null);
    setExpiresAt(null);
    setSessionNotice(notice);
    setSessionKey((k) => k + 1);
    setMode(nextMode);
  }, []);

  /** Starts a session with a CodeSentinel JWT that is already in hand (kept in memory only). */
  const startSession = useCallback(
    async (token) => {
      const claims = readTokenClaims(token);
      if (claims?.expiresAt && claims.expiresAt.getTime() <= Date.now()) {
        return { ok: false, message: 'This session has already expired. Continue with GitHub again.' };
      }
      setAccessToken(token);
      setExpiresAt(claims?.expiresAt ?? null);
      setProfile(null);
      setSessionNotice(null);
      setSessionKey((k) => k + 1);
      setMode('session');
      starting.current = true;
      try {
        return await loadProfile();
      } finally {
        starting.current = false;
      }
    },
    [loadProfile],
  );

  /**
   * The normal way in: the backend finished GitHub sign-in and left a single-use HttpOnly hand-off cookie.
   * Redeem it (POST /api/auth/exchange) and start the session. The JWT is never in a URL or in storage.
   */
  const completeGitHubSignIn = useCallback(
    async ({ signal } = {}) => {
      let issued;
      try {
        issued = await exchangeLoginHandoff({ signal });
      } catch (error) {
        if (error?.name === 'AbortError') return { ok: false, aborted: true };
        return { ok: false, message: error?.message ?? 'GitHub sign-in could not be completed.', code: error?.code ?? null };
      }
      return startSession(issued.accessToken);
    },
    [startSession],
  );

  /**
   * Test-harness only (VITE_E2E_TOKEN_LOGIN): sign in with a token issued by the E2E backend. The parser is loaded by a
   * dynamic import inside a branch that is constant-false in a normal build, so it is not in the production bundle.
   */
  const signInWithToken = useCallback(
    async (pasted) => {
      if (import.meta.env.VITE_E2E_TOKEN_LOGIN !== 'true') {
        return { ok: false, message: 'Signing in with a token is only available in the test harness.' };
      }
      const { extractToken } = await import('../services/e2eTokenLogin');
      const token = extractToken(pasted);
      if (!token) {
        return { ok: false, message: 'That does not look like a CodeSentinel access token. Paste the accessToken value, or the whole JSON response.' };
      }
      return startSession(token);
    },
    [startSession],
  );

  const enterDemo = useCallback(() => reset('demo'), [reset]);

  /** Phase K: ends the session on the server too, and forgets the chat transcripts of this tab. */
  const signOut = useCallback(() => {
    const wasSession = modeRef.current === 'session';
    reset('signed-out');
    clearChatTranscripts();
    if (wasSession) return logoutSession();
    return Promise.resolve();
  }, [reset]);

  // On load: one refresh restores the session from the HttpOnly cookie, without going to GitHub.
  useEffect(() => {
    if (modeRef.current !== 'restoring') return undefined;
    let cancelled = false;
    (async () => {
      const token = await refreshAccessToken();
      if (cancelled || modeRef.current !== 'restoring') return;
      if (!token) {
        setMode('signed-out');
        return;
      }
      const started = await startSession(token);
      if (!started.ok && started.error?.status === 401) reset('signed-out');
    })();
    return () => {
      cancelled = true;
    };
  }, [startSession, reset]);

  // A token refreshed anywhere (silent refresh, 401 retry) moves the expiry along.
  useEffect(
    () =>
      onAccessTokenChange((token) => {
        if (token) setExpiresAt(readTokenClaims(token)?.expiresAt ?? null);
      }),
    [],
  );

  // A minute before the JWT expires: refresh silently; only a failed refresh ends the session.
  useEffect(() => {
    if (mode !== 'session' || !expiresAt) return undefined;
    const ms = expiresAt.getTime() - Date.now() - REFRESH_AHEAD_MS;
    const id = setTimeout(async () => {
      const token = await refreshAccessToken();
      if (!token && modeRef.current === 'session') {
        reset('signed-out', { code: 'SESSION_EXPIRED', message: 'Your session expired. Sign in with GitHub again to continue.' });
      }
    }, Math.max(0, ms));
    return () => clearTimeout(id);
  }, [mode, expiresAt, reset]);

  // A 401 that a refresh could not fix ends the session the same way.
  useEffect(
    () =>
      onUnauthorized(() => {
        if (modeRef.current !== 'session' || starting.current) return;
        reset('signed-out', { code: 'UNAUTHORIZED', message: 'CodeSentinel no longer accepts this session. Sign in with GitHub again.' });
      }),
    [reset],
  );

  const identity = mode === 'session' ? profile : mode === 'demo' ? DEMO_IDENTITY : null;

  const value = useMemo(
    () => ({
      mode,
      identity,
      profile,
      profileStatus,
      profileError,
      expiresAt,
      sessionNotice,
      sessionKey,
      signInWithToken,
      completeGitHubSignIn,
      enterDemo,
      signOut,
      retryProfile: loadProfile,
    }),
    [mode, identity, profile, profileStatus, profileError, expiresAt, sessionNotice, sessionKey, signInWithToken, completeGitHubSignIn, enterDemo, signOut, loadProfile],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  return useContext(AuthContext);
}

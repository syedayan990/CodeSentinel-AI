import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { exchangeLoginHandoff, getMe } from '../services/codesentinelApi';
import { clearAccessToken, extractToken, onUnauthorized, readTokenClaims, setAccessToken } from '../services/session';
import { DEMO_IDENTITY } from '../data/demoIdentity';

/*
 * Two ways into the app:
 *  - 'session': you pressed "Continue with GitHub". After GitHub, the backend sends the browser to
 *    #/auth/callback with a single-use HttpOnly cookie, which is exchanged (POST /api/auth/exchange)
 *    for the CodeSentinel JWT. Your identity comes from GET /api/me, nothing else. All data comes
 *    from the API. (Pasting a token exists only for the E2E test harness, behind VITE_E2E_TOKEN_LOGIN.)
 *  - 'demo': no backend involved. A clearly-labelled demo identity and sample data.
 *
 * The JWT lives only in services/session.js memory. When it expires, or the backend answers 401,
 * the session ends: the token is dropped and you are sent back to sign-in with a short notice.
 * There is no refresh endpoint and no server-side logout; signing out only forgets the token here.
 *
 * `sessionKey` changes on every sign-in, demo entry and sign-out. The data providers are keyed on
 * it, so nothing from one session (or from demo mode) can leak into the next.
 *
 * Profile states for the header: idle -> loading -> ready | error.
 */

const AuthContext = createContext(null);

export function AuthProvider({ children }) {
  const [mode, setMode] = useState('signed-out'); // 'signed-out' | 'demo' | 'session'
  const [profile, setProfile] = useState(null);
  const [profileStatus, setProfileStatus] = useState('idle');
  const [profileError, setProfileError] = useState(null);
  const [expiresAt, setExpiresAt] = useState(null);
  const [sessionNotice, setSessionNotice] = useState(null);
  const [sessionKey, setSessionKey] = useState(0);
  const inflight = useRef(null);
  const modeRef = useRef(mode);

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
      return loadProfile();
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

  /** Test-harness only (VITE_E2E_TOKEN_LOGIN): sign in with a token issued by the E2E backend. */
  const signInWithToken = useCallback(
    async (pasted) => {
      const token = extractToken(pasted);
      if (!token) {
        return { ok: false, message: 'That does not look like a CodeSentinel access token. Paste the accessToken value, or the whole JSON response.' };
      }
      return startSession(token);
    },
    [startSession],
  );

  const enterDemo = useCallback(() => reset('demo'), [reset]);
  const signOut = useCallback(() => reset('signed-out'), [reset]);

  // When the JWT expires there is no refresh endpoint: end the session instead of failing later.
  useEffect(() => {
    if (mode !== 'session' || !expiresAt) return undefined;
    const ms = expiresAt.getTime() - Date.now();
    const id = setTimeout(() => {
      reset('signed-out', { code: 'SESSION_EXPIRED', message: 'Your session expired. Sign in with GitHub again to continue.' });
    }, Math.max(0, ms));
    return () => clearTimeout(id);
  }, [mode, expiresAt, reset]);

  // Any 401 from the API for the current token ends the session the same way.
  useEffect(
    () =>
      onUnauthorized(() => {
        if (modeRef.current !== 'session') return;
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

/*
 * The CodeSentinel application JWT lives only in this module's memory.
 *
 * It is never written to localStorage, sessionStorage, cookies or the URL, and it is never logged.
 * Phase K: a reload no longer signs you out. The backend keeps the session in an HttpOnly refresh cookie that script
 * cannot read; services/authSession.js asks it for a new access token on load and after a 401. The GitHub access
 * token never reaches the browser at all: the backend keeps it encrypted in its TokenVault.
 */

let accessToken = null;
const listeners = new Set();

export function getAccessToken() {
  return accessToken;
}

export function setAccessToken(token) {
  accessToken = token || null;
  listeners.forEach((fn) => fn(accessToken));
}

export function clearAccessToken() {
  setAccessToken(null);
}

export function onAccessTokenChange(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/**
 * Reads the public claims of a JWT for display (expiry, subject). This does NOT verify the token;
 * the backend does that on every request.
 */
export function readTokenClaims(token) {
  try {
    const payload = token.split('.')[1];
    const json = atob(payload.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(payload.length / 4) * 4, '='));
    const claims = JSON.parse(json);
    return {
      subject: claims.sub ?? null,
      expiresAt: typeof claims.exp === 'number' ? new Date(claims.exp * 1000) : null,
      issuedAt: typeof claims.iat === 'number' ? new Date(claims.iat * 1000) : null,
    };
  } catch {
    return null;
  }
}

/*
 * A 401 that a silent refresh could not fix (authSession.sendWithSession) means the session is over: drop the
 * in-memory token and send the person back to sign-in. apiClient and chatStream report it here; AuthContext
 * listens. A late 401 for a token that was already replaced is ignored.
 */
const unauthorizedListeners = new Set();

export function onUnauthorized(fn) {
  unauthorizedListeners.add(fn);
  return () => unauthorizedListeners.delete(fn);
}

export function reportUnauthorized(tokenUsed) {
  if (!tokenUsed || tokenUsed !== accessToken) return;
  unauthorizedListeners.forEach((fn) => fn());
}

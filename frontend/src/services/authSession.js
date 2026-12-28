/*
 * Phase K: the sign-in session behind the short-lived access JWT.
 *
 * The refresh token lives only in an HttpOnly cookie (Path=/api/auth) that script can never read. This module only
 * asks the backend to use it: POST /api/auth/refresh returns a new access JWT in the body (kept in memory by
 * session.js), POST /api/auth/logout ends the session. Both send X-CodeSentinel-Refresh: 1; the browser adds the
 * Origin, which the backend checks.
 *
 * refreshAccessToken() is single-flight: every caller in this tab that needs a new token while one refresh is running
 * waits for that same request (never two rotations from one tab).
 */
import { getAccessToken, reportUnauthorized, setAccessToken } from './session';

const HEADERS = { Accept: 'application/json', 'X-CodeSentinel-Refresh': '1' };

let inflight = null;

/** A fresh access token (also stored in memory), or null when there is no session any more. */
export function refreshAccessToken() {
  if (!inflight) {
    inflight = doRefresh().finally(() => {
      inflight = null;
    });
  }
  return inflight;
}

async function doRefresh() {
  let response;
  try {
    response = await fetch('/api/auth/refresh', { method: 'POST', credentials: 'same-origin', headers: HEADERS });
  } catch {
    return null;
  }
  if (!response.ok) return null;
  try {
    const body = await response.json();
    if (typeof body?.accessToken !== 'string' || !body.accessToken) return null;
    setAccessToken(body.accessToken);
    return body.accessToken;
  } catch {
    return null;
  }
}

/** Ends the session on the server (revokes the refresh token, clears the cookie). Never throws. */
export async function logoutSession() {
  try {
    await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin', headers: HEADERS });
  } catch {
    // offline: the in-memory token is dropped anyway; the cookie expires on its own
  }
}

/**
 * Sends a request with the current access token; on a 401, refreshes once (single-flight) and sends it again with the
 * new token. Only when that refresh fails is the session reported as ended. `send(token)` must return a Response.
 */
export async function sendWithSession(send) {
  const token = getAccessToken();
  const response = await send(token);
  if (response.status !== 401) return response;
  const fresh = await refreshAccessToken();
  if (!fresh) {
    reportUnauthorized(token);
    return response;
  }
  const retried = await send(fresh);
  if (retried.status === 401) reportUnauthorized(fresh);
  return retried;
}

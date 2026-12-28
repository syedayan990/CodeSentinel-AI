/*
 * Links that come from the API (citation URLs, the GitHub URL of a posted comment, the scope-upgrade
 * URL) are rendered as hrefs. Only absolute http(s) URLs are accepted, so a malformed or hostile
 * value such as "javascript:..." can never become a clickable link.
 */
/**
 * Where "Continue with GitHub" goes. VITE_OAUTH_START_URL wins. Otherwise (Phase L2): in development the backend's own
 * port (the Vite proxy forwards only /api); in a production build the same-origin path, which the reverse proxy
 * forwards to the backend (deploy/nginx).
 */
export function oauthStartUrl(env) {
  if (env?.VITE_OAUTH_START_URL) return env.VITE_OAUTH_START_URL;
  return env?.DEV ? 'http://localhost:8080/oauth2/authorization/github' : '/oauth2/authorization/github';
}

// written out (not oauthStartUrl(import.meta.env)) so a production build folds DEV to false and drops the dev URL
export const OAUTH_START_URL =
  import.meta.env.VITE_OAUTH_START_URL || (import.meta.env.DEV ? 'http://localhost:8080/oauth2/authorization/github' : '/oauth2/authorization/github');

export function safeExternalUrl(value) {
  if (typeof value !== 'string' || !value.trim()) return null;
  try {
    const url = new URL(value.trim());
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.href : null;
  } catch {
    return null;
  }
}

/**
 * The scope-upgrade URL is configured on the backend. It may be absolute, or a path on the backend
 * (which the Vite proxy does not forward), so a path is resolved against the OAuth start origin.
 */
export function resolveBackendUrl(value, startUrl = OAUTH_START_URL, pageOrigin = window.location.origin) {
  if (typeof value !== 'string' || !value.trim()) return null;
  const text = value.trim();
  if (text.startsWith('/') && !text.startsWith('//')) {
    try {
      // Phase L2: a relative OAuth start URL (production, same origin) means the backend is this page's origin
      const origin = startUrl.startsWith('/') ? pageOrigin : new URL(startUrl).origin;
      return safeExternalUrl(new URL(text, origin).href);
    } catch {
      return null;
    }
  }
  return safeExternalUrl(text);
}

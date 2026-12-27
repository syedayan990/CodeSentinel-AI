/*
 * Links that come from the API (citation URLs, the GitHub URL of a posted comment, the scope-upgrade
 * URL) are rendered as hrefs. Only absolute http(s) URLs are accepted, so a malformed or hostile
 * value such as "javascript:..." can never become a clickable link.
 */
export const OAUTH_START_URL = import.meta.env.VITE_OAUTH_START_URL || 'http://localhost:8080/oauth2/authorization/github';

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
export function resolveBackendUrl(value) {
  if (typeof value !== 'string' || !value.trim()) return null;
  const text = value.trim();
  if (text.startsWith('/') && !text.startsWith('//')) {
    try {
      return safeExternalUrl(new URL(text, new URL(OAUTH_START_URL).origin).href);
    } catch {
      return null;
    }
  }
  return safeExternalUrl(text);
}

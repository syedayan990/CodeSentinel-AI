/*
 * E2E harness only (VITE_E2E_TOKEN_LOGIN=true, set by playwright.config.js): parses a pasted CodeSentinel access token.
 * AuthContext loads this module with a dynamic import inside a branch that is constant-false in a normal build, so it
 * is not part of the production bundle (Phase K).
 */

/** Accepts either the bare token or the whole JSON body the OAuth success handler prints. */
export function extractToken(pasted) {
  const text = (pasted || '').trim();
  if (!text) return null;
  if (text.startsWith('{')) {
    try {
      const body = JSON.parse(text);
      return typeof body.accessToken === 'string' ? body.accessToken.trim() : null;
    } catch {
      return null;
    }
  }
  const bare = text.replace(/^Bearer\s+/i, '');
  return /^[\w-]+\.[\w-]+\.[\w-]+$/.test(bare) ? bare : null;
}

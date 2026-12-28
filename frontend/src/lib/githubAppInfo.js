import { getGitHubAppInfo } from '../services/codesentinelApi';

// Phase O2: one request per page load; the mode and the install link do not change while the app runs.
let cached = null;

/** {authMode: 'oauth'|'app', installUrl}; falls back to OAuth (no link) when the request fails, and retries later. */
export function loadGitHubAppInfo() {
  if (!cached) {
    cached = getGitHubAppInfo().catch(() => {
      cached = null;
      return { authMode: 'oauth', installUrl: '' };
    });
  }
  return cached;
}

/** Tests only: forget the cached answer. */
export function resetGitHubAppInfo() {
  cached = null;
}

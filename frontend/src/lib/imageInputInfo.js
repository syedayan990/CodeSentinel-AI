import { getImageInputInfo } from '../services/codesentinelApi';

// One request per page load; the server setting does not change while the app runs.
let cached = null;

/** {enabled}; off when the request fails, and asked again next time. */
export function loadImageInputInfo() {
  if (!cached) {
    cached = getImageInputInfo().catch(() => {
      cached = null;
      return { enabled: false };
    });
  }
  return cached;
}

/** Tests only: forget the cached answer. */
export function resetImageInputInfo() {
  cached = null;
}

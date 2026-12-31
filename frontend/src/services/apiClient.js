import { getAccessToken } from './session';
import { sendWithSession } from './authSession';

/**
 * Error raised for any non-2xx response. The backend answers errors with RFC 9457 ProblemDetail
 * bodies (common/GlobalExceptionHandler and the controller-level handlers): `title` and `code` carry
 * the machine code, `detail` the human message. Endpoint-specific members are kept as they are:
 *  - retryAfterSeconds (429 rate limit)
 *  - errors (400 validation, field -> message)
 *  - taintLabels, riskFlags (409 RISK_ACKNOWLEDGEMENT_REQUIRED)
 *  - requiredScope, upgradeUrl (409 SCOPE_UPGRADE_REQUIRED)
 * `problem` is the complete parsed body, so nothing the backend sent is lost.
 */
export class ApiError extends Error {
  constructor({ status, code, message, retryAfterSeconds = null, fieldErrors = null, problem = null }) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.retryAfterSeconds = retryAfterSeconds;
    this.fieldErrors = fieldErrors;
    this.problem = problem;
  }

  get taintLabels() {
    return Array.isArray(this.problem?.taintLabels) ? this.problem.taintLabels : [];
  }

  get riskFlags() {
    return Array.isArray(this.problem?.riskFlags) ? this.problem.riskFlags : [];
  }

  get requiredScope() {
    return typeof this.problem?.requiredScope === 'string' ? this.problem.requiredScope : null;
  }

  get upgradeUrl() {
    return typeof this.problem?.upgradeUrl === 'string' ? this.problem.upgradeUrl : null;
  }
}

const FALLBACK_MESSAGES = {
  401: 'Your session has expired or is not valid. Sign in again.',
  403: 'You do not have access to this resource.',
  404: 'Not found.',
  429: 'Too many requests. Try again shortly.',
  503: 'CodeSentinel is temporarily unavailable. Try again shortly.',
};

function retryAfterHeader(response) {
  const raw = response.headers?.get?.('Retry-After');
  // A missing header must stay "unknown": Number(null) would be 0 and show "Try again in 0 s." on every error.
  if (raw == null || String(raw).trim() === '') return null;
  const value = Number(raw);
  return Number.isFinite(value) && value >= 0 ? value : null;
}

/** Builds an ApiError from a failed response, keeping the whole ProblemDetail body. */
export async function readApiError(response, fallbackMessage = 'The request could not be completed.') {
  let body = null;
  try {
    body = await response.json();
  } catch {
    // Non-JSON error (for example an HTML page from a proxy); fall through to defaults.
  }
  const problem = body && typeof body === 'object' && !Array.isArray(body) ? body : null;
  return new ApiError({
    status: response.status,
    code: problem?.code || problem?.title || `HTTP_${response.status}`,
    message: problem?.detail || FALLBACK_MESSAGES[response.status] || fallbackMessage,
    retryAfterSeconds: problem?.retryAfterSeconds ?? retryAfterHeader(response),
    fieldErrors: problem?.errors ?? null,
    problem,
  });
}

export function networkError() {
  return new ApiError({
    status: 0,
    code: 'NETWORK_ERROR',
    message: 'The CodeSentinel server could not be reached. Is it running on the configured port?',
  });
}

export function noSessionError() {
  return new ApiError({ status: 401, code: 'NO_SESSION', message: 'Sign in to use the live API.' });
}

/**
 * Same-origin request to the CodeSentinel API. In development Vite proxies /api to the backend, so
 * the browser never needs CORS. The JWT goes in the Authorization header only, never the URL.
 */
export async function apiRequest(path, { method = 'GET', body, signal, headers = {} } = {}) {
  if (!getAccessToken()) throw noSessionError();

  // FormData goes as it is: the browser sets the multipart Content-Type with its boundary
  const form = body instanceof FormData;

  // A 401 gets one silent refresh (single-flight) and one retry; only a failed refresh ends the session
  let response;
  try {
    response = await sendWithSession((token) =>
      fetch(path, {
        method,
        signal,
        headers: {
          Accept: 'application/json',
          Authorization: `Bearer ${token}`,
          ...(body !== undefined && !form ? { 'Content-Type': 'application/json' } : {}),
          ...headers,
        },
        body: body === undefined || form ? body : JSON.stringify(body),
      }),
    );
  } catch (error) {
    if (error?.name === 'AbortError') throw error;
    throw networkError();
  }

  if (!response.ok) {
    throw await readApiError(response);
  }
  if (response.status === 204) return null;
  try {
    return await response.json();
  } catch {
    // For example an HTML page from a misconfigured proxy instead of the API's JSON.
    throw new ApiError({
      status: response.status,
      code: 'UNEXPECTED_RESPONSE',
      message: 'CodeSentinel answered with something other than JSON. Check that /api is forwarded to the application port.',
    });
  }
}

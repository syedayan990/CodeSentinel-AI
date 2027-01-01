import { ApiError, apiRequest, networkError, readApiError } from './apiClient';

/**
 * POST /api/auth/exchange  (auth/AuthExchangeController)
 * Finishes "Continue with GitHub": after the GitHub callback the backend left a single-use, HttpOnly hand-off
 * cookie (script can't read it) and sent the browser to #/auth/callback. This call redeems it for the
 * CodeSentinel JWT, which comes back only in this response body and is then kept in memory.
 * The X-CodeSentinel-Login header is required by the backend (it forces a CORS preflight for any other site).
 * @returns {Promise<{accessToken:string, tokenType:string, expiresIn:number}>}
 */
export async function exchangeLoginHandoff({ signal } = {}) {
  let response;
  try {
    response = await fetch('/api/auth/exchange', {
      method: 'POST',
      signal,
      credentials: 'same-origin',
      headers: { Accept: 'application/json', 'X-CodeSentinel-Login': '1' },
    });
  } catch (error) {
    if (error?.name === 'AbortError') throw error;
    throw networkError();
  }
  if (!response.ok) throw await readApiError(response, 'GitHub sign-in could not be completed.');
  let body = null;
  try {
    body = await response.json();
  } catch {
    // handled below
  }
  if (!body || typeof body.accessToken !== 'string' || !body.accessToken) {
    throw new ApiError({ status: response.status, code: 'UNEXPECTED_RESPONSE', message: 'CodeSentinel did not return a session.' });
  }
  return body;
}

/**
 * GET /api/github/access  (github/GitHubController, GitHubAccessResponse)
 * Whether GET /api/github/repos includes private repositories (true only with GitHub's "repo" scope).
 * @returns {Promise<{privateRepositories:boolean}>}
 */
export function getGitHubAccess(options) {
  return apiRequest('/api/github/access', options);
}

/**
 * GET /api/github/app  (github/app/GitHubAppController)
 * How repository access works ("oauth" or "app") and, in App mode, where to install the GitHub App.
 * @returns {Promise<{authMode:string, installUrl:string}>}
 */
export function getGitHubAppInfo(options) {
  return apiRequest('/api/github/app', options);
}

/**
 * GET /api/chat/image-read  (rag/image/ImageReadController)
 * @returns {Promise<{enabled:boolean}>}
 */
export function getImageInputInfo(options) {
  return apiRequest('/api/chat/image-read', options);
}

/**
 * POST /api/chat/image-read, multipart field "image". The text is '' when the image has nothing useful.
 * @returns {Promise<{text:string}>}
 */
export function readImage(file, options = {}) {
  const body = new FormData();
  body.append('image', file);
  return apiRequest('/api/chat/image-read', { ...options, method: 'POST', body });
}

/*
 * Adapters for the CodeSentinel REST API. Every shape below was read from the backend source
 * (controllers and DTO records) on 2026-12-26; nothing here is guessed.
 *
 * Used only in authenticated mode (a pasted CodeSentinel JWT). Demo mode never mounts the live
 * providers that call these. Writes (connect, index, review, draft actions, approval decisions)
 * happen only after an explicit user action; an APPROVE can make the backend outbox post to GitHub.
 */

/**
 * GET /api/me  (api/MeController, user/MeResponse)
 * @returns {Promise<{id:number, githubId:number, login:string, name:string|null, avatarUrl:string|null, role:string}>}
 * The backend does not return the user's email here.
 */
export function getMe(options) {
  return apiRequest('/api/me', options);
}

/**
 * GET /api/github/repos?page=n  (github/GitHubController, GitHubRepo)
 * Calls GitHub with your stored token on the server side.
 * Wire shape: GitHubRepo is the same record the server reads from GitHub, and its @JsonProperty names
 * apply when it is written too, so the response uses GitHub's snake_case keys:
 *   {id, full_name, default_branch, private, description, html_url}
 * This adapter returns the camelCase shape the UI uses and drops entries without a usable full name.
 * @returns {Promise<Array<{id:number, fullName:string, defaultBranch:string|null, isPrivate:boolean, description:string|null, htmlUrl:string|null}>>}
 */
export async function listGitHubRepos(page = 1, options) {
  const body = await apiRequest(`/api/github/repos?page=${encodeURIComponent(page)}`, options);
  return Array.isArray(body) ? body.map(toGitHubRepo).filter(Boolean) : [];
}

const str = (v) => (typeof v === 'string' && v.length > 0 ? v : null);

/** Maps one /api/github/repos entry (snake_case; camelCase also accepted) to the UI shape, or null. */
export function toGitHubRepo(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const fullName = str(raw.full_name) ?? str(raw.fullName);
  if (!fullName) return null;
  return {
    id: raw.id ?? fullName,
    fullName,
    defaultBranch: str(raw.default_branch) ?? str(raw.defaultBranch),
    isPrivate: Boolean(raw.private ?? raw.isPrivate),
    description: str(raw.description),
    htmlUrl: str(raw.html_url) ?? str(raw.htmlUrl),
  };
}

/**
 * GET /api/repos  (repos/RepoController, RepoResponse)
 * status is one of CONNECTED | INDEXING | READY | FAILED.
 * @returns {Promise<Array<{id:number, githubRepoId:number, fullName:string, defaultBranch:string, isPrivate:boolean, status:string, createdAt:string}>>}
 */
export function listConnectedRepos(options) {
  return apiRequest('/api/repos', options);
}

/**
 * POST /api/repos  body {fullName}  -> 201 RepoResponse
 * fullName must match ^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$ (ConnectRepoRequest).
 */
export function connectRepo(fullName, options) {
  return apiRequest('/api/repos', { ...options, method: 'POST', body: { fullName } });
}

export const REPO_FULL_NAME = /^[A-Za-z0-9_.-]{1,100}\/[A-Za-z0-9_.-]{1,100}$/;

/**
 * POST /api/repos/{repoId}/index  -> 202 IndexJobResponse
 * GET  /api/index-jobs/{jobId}     -> IndexJobResponse
 * IndexJobResponse: {id, repoId, status, phase, processedFiles, totalFiles, progressPercent, chunksCreated,
 *   commitSha, errorMessage, startedAt, finishedAt, mode (FULL|INCREMENTAL), triggerSource (MANUAL|WEBHOOK),
 *   baseSha, removedFiles, skippedFiles, limitReached (eligible files left out by the max-files cap),
 *   skippedSample (up to 50 skipped paths), skippedBinary, chunksReused, chunksEmbedded, embeddingTokens}
 * Errors: 409 INDEX_JOB_ALREADY_ACTIVE; 429 RATE_LIMITED (hourly re-index limit) or INDEX_BUDGET_EXCEEDED, both with
 *   Retry-After (shown as "Try again in N s").
 */
export function startIndexing(repoId, options) {
  return apiRequest(`/api/repos/${encodeURIComponent(repoId)}/index`, { ...options, method: 'POST' });
}

export function getIndexJob(jobId, options) {
  return apiRequest(`/api/index-jobs/${encodeURIComponent(jobId)}`, options);
}

/**
 * POST /api/chat  body {repoId, question (3..2000 chars)}  (rag/api/ChatController)
 * @returns ChatAnswer {answer, found, grounded, citations[{id, filePath, startLine, endLine, symbol, url}],
 *   llmCalled, model, usage{promptTokens, completionTokens, totalTokens}, retrieval{vectorHits, keywordHits,
 *   excerptsSent, bestDistance}, latencyMs,
 *   answeredBy (llm|not_found_gate|cache|semantic_cache|symbol_index|technology_check)}
 * Note: answering may call a paid model. The UI uses the streaming endpoint (services/chatStream.js).
 */
export function askQuestion(repoId, question, options) {
  return apiRequest('/api/chat', { ...options, method: 'POST', body: { repoId, question } });
}

/**
 * POST /api/agent/runs  body {repoId, goal (<=500), prNumber?, maxSteps? (1..15), maxTokens? (8000..1000000)}
 * GET  /api/agent/runs/{uuid}
 * AgentRunResponse: {id, repoId, prNumber, goal, status, maxSteps, stepsUsed, totalTokens, model, errorCode,
 *   createdAt, startedAt, finishedAt, result: ReviewReport|null, steps[{stepNo, tool, status, outputChars,
 *   errorCode, startedAt, durationMs}], taintLabels[]}
 * ReviewReport: {summary, findings[{file, line, scope (LINE|FILE), severity (LOW|MEDIUM|HIGH|CRITICAL), title,
 *   explanation, suggestion}], validation{received, accepted, rejected{}, summaryTruncated}}
 * There is no endpoint that lists past runs.
 */
export function startReviewRun(request, options) {
  return apiRequest('/api/agent/runs', { ...options, method: 'POST', body: request });
}

export function getReviewRun(runId, options) {
  return apiRequest(`/api/agent/runs/${encodeURIComponent(runId)}`, options);
}

/**
 * POST /api/agent-runs/{id}/cancel -> 200 run summary (status CANCELLED); 409 RUN_FINISHED / RUN_EXECUTING.
 * Cooperative: a running review stops before its next step; nothing already posted to GitHub is undone.
 */
export function cancelAgentRun(runId, options) {
  return apiRequest(`/api/agent-runs/${encodeURIComponent(runId)}/cancel`, { ...options, method: 'POST' });
}

/** GET /api/agent-runs?repoId=&status=&page=&size= -> {items, page, size, total} (summaries only). */
export function listAgentRuns({ repoId, status, page = 0, size = 20 } = {}, options) {
  const q = new URLSearchParams({ page: String(page), size: String(size) });
  if (repoId != null) q.set('repoId', String(repoId));
  if (status) q.set('status', status);
  return apiRequest(`/api/agent-runs?${q}`, options);
}

/** DELETE /api/repos/{id} -> 204 (soft disconnect); 409 REPO_BUSY while indexing or reviewing. */
export function disconnectRepo(repoId, options) {
  return apiRequest(`/api/repos/${encodeURIComponent(repoId)}`, { ...options, method: 'DELETE' });
}

/** GET /api/repos/{id}/index-jobs?page=&size= -> {items: IndexJobResponse[], page, size, total}. */
export function listIndexJobs(repoId, { page = 0, size = 20 } = {}, options) {
  return apiRequest(`/api/repos/${encodeURIComponent(repoId)}/index-jobs?page=${page}&size=${size}`, options);
}

/**
 * GET /api/me/usage -> {chat: {used, limit, resetsAt}, indexing: {used, limit, resetsAt},
 * chatRequests: {limit, remaining, resetsInSeconds}, indexRequests: {...}}. used is null when it cannot be read.
 */
export function getUsage(options) {
  return apiRequest('/api/me/usage', options);
}

/**
 * GET /api/me/observability?days= (1..30) -> the signed-in user's own activity over the last `days` UTC days:
 * {days, dayZone: 'UTC', from, to, repos: {STATUS: n}, indexing: {jobs, done, failed, active, chunksReused,
 * chunksEmbedded, embeddingTokens, skippedFiles, skippedBinary, perDay: [{day, jobs, chunksReused, chunksEmbedded,
 * embeddingTokens}]}, agentRuns: {total, byStatus, byKind, tokens, perDay: [{day, runs, tokens}]},
 * approvals: {byStatus, executions}, today: <same shape as /api/me/usage>}. Numbers only.
 */
export function getObservability(days = 7, options) {
  return apiRequest(`/api/me/observability?days=${encodeURIComponent(days)}`, options);
}

/** POST /api/agent/runs/{id}/actions  body {goal (<=500)}: drafts proposals that then wait for approval. */
export function draftActions(runId, goal, options) {
  return apiRequest(`/api/agent/runs/${encodeURIComponent(runId)}/actions`, { ...options, method: 'POST', body: { goal } });
}

/**
 * GET /api/approvals?status=PENDING|APPROVED|REJECTED|EXPIRED&runId=uuid
 * GET /api/approvals/{uuid}
 * ApprovalView: {id, runId, repoId, repoFullName, actionType (CREATE_ISSUE|COMMENT_ON_PR), status, title,
 *   prNumber, body, payloadSha256, createdAt, expiresAt, decidedAt, execution{status, attempts, externalUrl,
 *   lastErrorCode, completedAt}|null, tainted, taintLabels[], riskFlags[], requiresRiskAcknowledgement}
 */
export function listApprovals({ status, runId } = {}, options) {
  const query = new URLSearchParams();
  if (status) query.set('status', status);
  if (runId) query.set('runId', runId);
  const qs = query.toString();
  return apiRequest(`/api/approvals${qs ? `?${qs}` : ''}`, options);
}

export function getApproval(id, options) {
  return apiRequest(`/api/approvals/${encodeURIComponent(id)}`, options);
}

/**
 * POST /api/approvals/{uuid}  body {decision: APPROVE|REJECT, acknowledgeRisks?: boolean}
 * -> DecisionResult {approval: ApprovalView, alreadyDecided}
 * APPROVE on a proposal with requiresRiskAcknowledgement=true and no acknowledgement is refused with
 * a ProblemDetail (code RISK_ACKNOWLEDGEMENT_REQUIRED). An approval is the only thing that lets the
 * backend's outbox post to GitHub.
 */
export function decideApproval(id, decision, acknowledgeRisks, options) {
  return apiRequest(`/api/approvals/${encodeURIComponent(id)}`, {
    ...options,
    method: 'POST',
    body: { decision, ...(acknowledgeRisks ? { acknowledgeRisks: true } : {}) },
  });
}

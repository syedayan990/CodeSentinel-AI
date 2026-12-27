/*
 * Test data shaped exactly like the backend DTO records (verified from source):
 * MeResponse, RepoResponse, GitHubRepo, IndexJobResponse, AgentRunResponse, ApprovalView.
 */

function base64url(value) {
  return btoa(JSON.stringify(value)).replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_');
}

/** An unsigned, test-only JWT with the claims JwtService issues. The signature is a placeholder. */
export function makeJwt({ sub = '7', expInSeconds = 900 } = {}) {
  const now = Math.floor(Date.now() / 1000);
  return `${base64url({ alg: 'HS256', typ: 'JWT' })}.${base64url({ sub, iss: 'codesentinel', login: 'octo-dev', roles: ['USER'], iat: now, exp: now + expInSeconds })}.test-signature`;
}

export const ME = { id: 7, githubId: 4242, login: 'octo-dev', name: 'Octo Developer', avatarUrl: null, role: 'USER' };

export function repo(overrides = {}) {
  return {
    id: 11,
    githubRepoId: 9001,
    fullName: 'octo-org/ledger-api',
    defaultBranch: 'main',
    isPrivate: true,
    status: 'READY',
    createdAt: '2026-12-20T10:00:00Z',
    ...overrides,
  };
}

/*
 * GET /api/github/repos entry exactly as the backend writes it: GitHubRepo's @JsonProperty names are
 * snake_case in both directions. Overrides use the UI's camelCase names for readability.
 */
export function gitHubRepo(overrides = {}) {
  const r = {
    id: 5001,
    fullName: 'octo-org/billing-worker',
    defaultBranch: 'main',
    isPrivate: false,
    description: 'Billing background jobs',
    htmlUrl: 'https://github.com/octo-org/billing-worker',
    ...overrides,
  };
  return { id: r.id, full_name: r.fullName, default_branch: r.defaultBranch, private: r.isPrivate, description: r.description, html_url: r.htmlUrl };
}

export function indexJob(overrides = {}) {
  return {
    id: 301,
    repoId: 11,
    status: 'RUNNING',
    phase: 'EMBEDDING',
    processedFiles: 40,
    totalFiles: 100,
    progressPercent: 40,
    chunksCreated: 280,
    commitSha: 'abcdef1234567890abcdef1234567890abcdef12',
    errorMessage: null,
    startedAt: '2026-12-26T09:00:00Z',
    finishedAt: null,
    mode: 'FULL',
    triggerSource: 'MANUAL',
    baseSha: null,
    removedFiles: 0,
    skippedFiles: 0,
    limitReached: false,
    skippedSample: [],
    skippedBinary: 0,
    chunksReused: 0,
    chunksEmbedded: 0,
    embeddingTokens: 0,
    ...overrides,
  };
}

export const RUN_ID = '0b9f3c2e-4d5a-4f6b-8c7d-9e0f1a2b3c4d';
export const ACTION_RUN_ID = '1c0a4d3f-5e6b-4a7c-9d8e-0f1a2b3c4d5e';

export function agentRun(overrides = {}) {
  return {
    id: RUN_ID,
    repoId: 11,
    prNumber: 57,
    goal: 'Check the refund flow.',
    status: 'QUEUED',
    maxSteps: 8,
    stepsUsed: 0,
    totalTokens: null,
    model: null,
    errorCode: null,
    createdAt: '2026-12-26T09:00:00Z',
    startedAt: null,
    finishedAt: null,
    result: null,
    steps: [],
    taintLabels: [],
    ...overrides,
  };
}

export const REPORT = {
  summary: 'The refund handler skips the ownership check.',
  findings: [
    {
      file: 'src/main/java/org/octo/RefundController.java',
      line: 42,
      scope: 'LINE',
      severity: 'CRITICAL',
      title: 'Missing ownership check',
      explanation: 'Any caller can refund any payment.',
      suggestion: 'if (!owner) throw new NotFound();',
    },
    { file: 'src/test/java/org/octo/RefundTest.java', line: null, scope: 'FILE', severity: 'LOW', title: 'No negative test', explanation: 'Add one.', suggestion: null },
  ],
  validation: { received: 3, accepted: 2, rejected: { LINE_NOT_IN_DIFF: 1 }, summaryTruncated: false },
};

export const APPROVAL_ID = '2d1b5e40-6f7c-4b8d-8e9f-1a2b3c4d5e6f';

export function approval(overrides = {}) {
  return {
    id: APPROVAL_ID,
    runId: ACTION_RUN_ID,
    repoId: 11,
    repoFullName: 'octo-org/ledger-api',
    actionType: 'COMMENT_ON_PR',
    status: 'PENDING',
    title: 'Ownership check missing in refund',
    prNumber: 57,
    body: 'The refund endpoint does not verify ownership.',
    payloadSha256: 'f'.repeat(64),
    createdAt: '2026-12-26T09:10:00Z',
    expiresAt: new Date(Date.now() + 6 * 3600_000).toISOString(),
    decidedAt: null,
    execution: null,
    tainted: true,
    taintLabels: ['UNTRUSTED_REPO_CONTENT'],
    riskFlags: [],
    requiresRiskAcknowledgement: false,
    ...overrides,
  };
}

/** RFC 9457 ProblemDetail as GlobalExceptionHandler writes it. */
export function problem(status, code, detail, extra = {}) {
  return { type: 'about:blank', title: code, status, detail, instance: '/api/x', code, ...extra };
}

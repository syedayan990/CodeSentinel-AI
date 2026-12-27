import { ago } from './time';

/*
 * A finished PR review, shaped like AgentRunResponse.result (ReviewReport). Step tool names are the
 * agent's real tools (agent/tools/RepoTools): getPrDiff, readFile, searchCode.
 */

export const REVIEW_STEP_PLAN = [
  { tool: 'getPrDiff', label: 'Read the pull request diff', ms: 1100 },
  { tool: 'readFile', label: 'Open RefundController.java at the head commit', ms: 900 },
  { tool: 'searchCode', label: 'Search callers of RefundService.refund', ms: 1000 },
  { tool: 'readFile', label: 'Open RefundService.java at the head commit', ms: 800 },
  { tool: 'searchCode', label: 'Search for existing authorization checks', ms: 900 },
  { tool: 'report', label: 'Validate findings against the diff', ms: 1100 },
];

export const DEMO_REVIEW_REPORT = {
  summary:
    'Adds partial refunds through a new POST /payments/{id}/refunds endpoint. The core refund logic is sound, but the endpoint does not check that the caller owns the payment, and the amount is parsed from a double, which can lose cents. Two smaller issues concern a missing audit event and an unbounded page size.',
  findings: [
    {
      file: 'src/main/java/com/harbor/payments/refund/RefundController.java',
      line: 42,
      scope: 'LINE',
      severity: 'CRITICAL',
      title: 'Refund endpoint does not check payment ownership',
      explanation:
        'The handler loads the payment by id and refunds it without comparing payment.merchantId() to the authenticated merchant. Any merchant with a valid token can refund another merchant\'s payment by guessing or enumerating ids.',
      suggestion: `Payment payment = payments.require(paymentId);
if (!payment.merchantId().equals(principal.merchantId())) {
    throw new PaymentNotFoundException(paymentId);   // same answer as "does not exist"
}`,
    },
    {
      file: 'src/main/java/com/harbor/payments/refund/RefundRequest.java',
      line: 11,
      scope: 'LINE',
      severity: 'HIGH',
      title: 'Refund amount is a double',
      explanation:
        'amount is declared as double and converted with BigDecimal.valueOf. Values such as 0.29 cannot be represented exactly, so some refunds will be one minor unit off and fail the exceeds-capture check.',
      suggestion: `public record RefundRequest(
        @NotNull @Positive @Digits(integer = 12, fraction = 2) BigDecimal amount,
        @NotBlank String currency) {
}`,
    },
    {
      file: 'src/main/java/com/harbor/payments/refund/RefundService.java',
      line: 67,
      scope: 'LINE',
      severity: 'MEDIUM',
      title: 'Refunds are not written to the audit log',
      explanation:
        'Captures and voids publish a PaymentAuditEvent, but the new refund path does not. Finance reconciliation relies on that stream, so refunds would be invisible to it.',
      suggestion: `auditEvents.publish(PaymentAuditEvent.refunded(payment.id(), amount, principal.id()));`,
    },
    {
      file: 'src/main/java/com/harbor/payments/refund/RefundController.java',
      line: 71,
      scope: 'LINE',
      severity: 'LOW',
      title: 'Refund history accepts any page size',
      explanation:
        'GET /payments/{id}/refunds passes the size parameter straight into PageRequest. A large value loads every refund row in one query.',
      suggestion: `int pageSize = Math.min(Math.max(size, 1), 100);`,
    },
    {
      file: 'src/test/java/com/harbor/payments/refund/RefundControllerTest.java',
      line: null,
      scope: 'FILE',
      severity: 'LOW',
      title: 'No test covers a refund on another merchant\'s payment',
      explanation:
        'The new tests cover the happy path and the exceeds-capture case. A test for the cross-merchant case would have caught the critical finding above and will keep it fixed.',
      suggestion: null,
    },
  ],
  validation: { received: 7, accepted: 5, rejected: { LINE_NOT_IN_DIFF: 1, DUPLICATE: 1 }, summaryTruncated: false },
};

// DEMO DATA for the overview. The backend has no endpoint that lists past runs.
export const RECENT_REVIEWS = [
  { id: 'r1', repo: 'harbor-labs/payments-gateway', prNumber: 214, title: 'Add partial refunds', status: 'COMPLETED', counts: { CRITICAL: 1, HIGH: 1, MEDIUM: 1, LOW: 2 }, at: ago.minutes(14) },
  { id: 'r2', repo: 'harbor-labs/ledger-service', prNumber: 88, title: 'Batch settlement export', status: 'COMPLETED', counts: { CRITICAL: 0, HIGH: 0, MEDIUM: 1, LOW: 1 }, at: ago.minutes(1180) },
  { id: 'r3', repo: 'harbor-labs/notification-hub', prNumber: 31, title: 'Retry webhook deliveries', status: 'INCOMPLETE', counts: { CRITICAL: 0, HIGH: 1, MEDIUM: 0, LOW: 0 }, at: ago.minutes(2900) },
];

export const DEMO_REVIEW_META = {
  prNumber: 214,
  prTitle: 'Add partial refunds',
  author: 'demo-author',
  baseBranch: 'main',
  headBranch: 'feature/partial-refunds',
  changedFiles: 6,
  additions: 248,
  deletions: 31,
  model: 'gpt-5.4-mini',
  totalTokens: 41_320,
  taintLabels: ['UNTRUSTED_REPO_CONTENT'],
};

/*
 * Scripted answers for the simulated Code Chat. Each answer is shaped like the backend's ChatAnswer
 * (answer, found, grounded, citations, llmCalled, model, usage, retrieval, latencyMs, answeredBy, suggestions).
 * `excerpt` on a citation is demo-only: the real API returns locations, not code.
 */

const SHA = '9f3c2a7e41d0b6c8a2f9e5d17b4c03a6e8f12d94';
const link = (repo, path, start, end) => `https://github.com/${repo}/blob/${SHA}/${path}#L${start}-L${end}`;

function cite(repo, id, filePath, startLine, endLine, symbol, excerpt) {
  return { id, filePath, startLine, endLine, symbol, url: link(repo, filePath, startLine, endLine), excerpt };
}

const PAYMENTS = 'harbor-labs/payments-gateway';

const retryAnswer = {
  keywords: ['retry', 'retries', 'backoff', 'idempot', 'charge'],
  answer: `Card charges are retried by **\`ChargeRetryPolicy\`**, and only for failures the acquirer marks as transient [1]. A retry never creates a second charge because every attempt reuses the same idempotency key [2][3].

### How a charge is retried

1. \`PaymentService.charge\` derives the idempotency key from the order id before the first call [2].
2. It loads the pending payment by that key, or saves a new one, inside the same transaction [2][3].
3. Each attempt goes through \`retryTemplate.execute\`, and \`ChargeRetryPolicy.shouldRetry\` decides whether another attempt follows [1][2].
4. The delay grows exponentially with jitter and stops at three attempts:

\`\`\`java
Duration delay = BASE_DELAY.multipliedBy(1L << (attempt - 1));
long jitterMs = random.nextLong(delay.toMillis() / 4 + 1);
return delay.plusMillis(jitterMs).compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay.plusMillis(jitterMs);
\`\`\`

### Which failures are retried

| Failure code | Retried | Source |
|---|---|---|
| \`TIMEOUT\` | yes | [1] |
| \`ACQUIRER_UNAVAILABLE\` | yes | [1] |
| \`RATE_LIMITED\` | yes | [1] |
| \`CARD_DECLINED\` | no | [1] |
| \`INSUFFICIENT_FUNDS\` | no | [1] |

Not shown in the indexed code: how failed charges are reported to the merchant.`,
  found: true,
  grounded: true,
  llmCalled: true,
  model: 'gpt-5.4-mini',
  answeredBy: 'llm',
  latencyMs: 2140,
  usage: { promptTokens: 3812, completionTokens: 286, totalTokens: 4098 },
  suggestions: ['How does `ChargeRetryPolicy.shouldRetry` work?', 'What is configured in `V14__payment_idempotency.sql`?', 'Explain the architecture of this project'],
  retrieval: { vectorHits: 12, keywordHits: 7, excerptsSent: 6, bestDistance: 0.182 },
  citations: [
    cite(PAYMENTS, 1, 'src/main/java/com/harbor/payments/retry/ChargeRetryPolicy.java', 24, 58, 'ChargeRetryPolicy.shouldRetry', [
      [24, 'public boolean shouldRetry(ChargeFailure failure, int attempt) {'],
      [25, '    if (attempt >= MAX_ATTEMPTS) {'],
      [26, '        return false;'],
      [27, '    }'],
      [28, '    // Declines are answers, not outages: retrying them only annoys the issuer.'],
      [29, '    return switch (failure.code()) {'],
      [30, '        case TIMEOUT, ACQUIRER_UNAVAILABLE, RATE_LIMITED -> true;'],
      [31, '        case CARD_DECLINED, INSUFFICIENT_FUNDS, FRAUD_SUSPECTED -> false;'],
      [32, '        default -> failure.transientHint();'],
      [33, '    };'],
      [34, '}'],
    ]),
    cite(PAYMENTS, 2, 'src/main/java/com/harbor/payments/PaymentService.java', 87, 112, 'PaymentService.charge', [
      [87, '@Transactional'],
      [88, 'public Payment charge(Order order, PaymentMethod method) {'],
      [89, '    String idempotencyKey = IdempotencyKeys.forOrder(order.id());'],
      [90, '    Payment payment = payments.findByIdempotencyKey(idempotencyKey)'],
      [91, '            .orElseGet(() -> payments.save(Payment.pending(order, idempotencyKey)));'],
      [92, '    return retryTemplate.execute(attempt -> acquirer.charge(payment, method, idempotencyKey));'],
      [93, '}'],
    ]),
    cite(PAYMENTS, 3, 'src/main/resources/db/migration/V14__payment_idempotency.sql', 1, 9, null, [
      [1, 'ALTER TABLE payments'],
      [2, '    ADD COLUMN idempotency_key VARCHAR(64);'],
      [3, ''],
      [4, 'CREATE UNIQUE INDEX ux_payments_idempotency_key'],
      [5, '    ON payments (idempotency_key);'],
    ]),
  ],
};

const webhookAnswer = {
  keywords: ['webhook', 'signature', 'verify', 'hmac', 'stripe', 'callback'],
  answer: `Incoming acquirer webhooks are verified in **\`WebhookSignatureVerifier.verify\`** before any payload is parsed [1]. It recomputes an HMAC-SHA256 over the raw request body with the shared secret and compares it using \`MessageDigest.isEqual\`, which is constant-time [1].

Replay protection comes from the timestamp header: events older than five minutes are rejected, and the event id is recorded in \`processed_webhook_events\` so a duplicate delivery is acknowledged without being processed again [2].`,
  found: true,
  grounded: true,
  llmCalled: true,
  model: 'gpt-5.4-mini',
  answeredBy: 'llm',
  latencyMs: 1730,
  usage: { promptTokens: 2964, completionTokens: 171, totalTokens: 3135 },
  retrieval: { vectorHits: 9, keywordHits: 5, excerptsSent: 4, bestDistance: 0.214 },
  citations: [
    cite(PAYMENTS, 1, 'src/main/java/com/harbor/payments/webhook/WebhookSignatureVerifier.java', 31, 52, 'WebhookSignatureVerifier.verify', [
      [31, 'public void verify(byte[] rawBody, String signatureHeader, Instant sentAt) {'],
      [32, '    if (sentAt.isBefore(clock.instant().minus(MAX_AGE))) {'],
      [33, '        throw new WebhookRejectedException("stale event");'],
      [34, '    }'],
      [35, '    byte[] expected = hmacSha256(secret, rawBody);'],
      [36, '    byte[] actual = HexFormat.of().parseHex(signatureHeader);'],
      [37, '    if (!MessageDigest.isEqual(expected, actual)) {'],
      [38, '        throw new WebhookRejectedException("bad signature");'],
      [39, '    }'],
      [40, '}'],
    ]),
    cite(PAYMENTS, 2, 'src/main/java/com/harbor/payments/webhook/WebhookController.java', 44, 63, 'WebhookController.receive', [
      [44, '@PostMapping("/webhooks/acquirer")'],
      [45, 'public ResponseEntity<Void> receive(@RequestBody byte[] body, @RequestHeader HttpHeaders headers) {'],
      [46, '    verifier.verify(body, headers.getFirst(SIGNATURE), sentAt(headers));'],
      [47, '    AcquirerEvent event = parser.parse(body);'],
      [48, '    if (!processedEvents.markProcessed(event.id())) {'],
      [49, '        return ResponseEntity.ok().build();   // duplicate delivery'],
      [50, '    }'],
      [51, '    dispatcher.dispatch(event);'],
      [52, '    return ResponseEntity.accepted().build();'],
      [53, '}'],
    ]),
  ],
};

const symbolAnswer = {
  keywords: ['where is', 'defined', 'refundservice', 'refund'],
  answer: `\`RefundService\` is defined in \`src/main/java/com/harbor/payments/refund/RefundService.java\` (lines 18–94) [1]. Its public entry point is \`refund(PaymentId, Money)\`, which rejects partial refunds that would exceed the captured amount [1].`,
  found: true,
  grounded: true,
  llmCalled: false,
  model: null,
  answeredBy: 'symbol_index',
  latencyMs: 46,
  usage: null,
  retrieval: { vectorHits: 0, keywordHits: 1, excerptsSent: 1, bestDistance: null },
  citations: [
    cite(PAYMENTS, 1, 'src/main/java/com/harbor/payments/refund/RefundService.java', 18, 94, 'RefundService', [
      [18, '@Service'],
      [19, 'public class RefundService {'],
      [20, ''],
      [21, '    public Refund refund(PaymentId paymentId, Money amount) {'],
      [22, '        Payment payment = payments.require(paymentId);'],
      [23, '        if (amount.isGreaterThan(payment.refundableAmount())) {'],
      [24, '            throw new RefundExceedsCaptureException(paymentId, amount);'],
      [25, '        }'],
    ]),
  ],
};

export const NOT_FOUND_ANSWER = {
  // the backend's ChatAnswer.NOT_FOUND_MESSAGE (answer-policy v2), so the demo shows what the live app shows
  answer:
    "This question is not about this repository, or the indexed code has nothing on it. Ask about this repository's code, structure or configuration.",
  found: false,
  grounded: false,
  llmCalled: false,
  model: null,
  answeredBy: 'not_found_gate',
  latencyMs: 212,
  usage: null,
  retrieval: { vectorHits: 3, keywordHits: 0, excerptsSent: 0, bestDistance: 0.611 },
  citations: [],
};

export const CHAT_SCRIPTS = [retryAnswer, webhookAnswer, symbolAnswer];

export function pickScriptedAnswer(question) {
  const q = question.toLowerCase();
  return CHAT_SCRIPTS.find((script) => script.keywords.some((k) => q.includes(k))) ?? NOT_FOUND_ANSWER;
}

export const SUGGESTED_QUESTIONS = [
  'How are failed card charges retried, and can a retry double-charge?',
  'Where are acquirer webhook signatures verified?',
  'Where is RefundService defined?',
  'Which endpoints accept unauthenticated requests?',
];

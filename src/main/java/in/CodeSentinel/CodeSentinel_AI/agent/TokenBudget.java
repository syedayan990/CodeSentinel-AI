package in.CodeSentinel.CodeSentinel_AI.agent;

import org.springframework.ai.chat.metadata.Usage;

import java.util.Optional;

/**
 * Token budget for one run, enforced BEFORE every model call.
 *
 * <p>Before a call the caller estimates the request's input tokens ({@link #estimate}) and asks for a
 * {@link Reservation} of {@code input + maxOutputTokensPerCall}. No reservation (input over the per-call cap,
 * or not enough left of {@code maxTotalTokens}) means the call must not be made. After the call
 * {@link #settle} charges the provider's reported usage when it is reliable, and otherwise the full
 * reservation: missing usage is never treated as zero. The output cap itself is sent to the provider with
 * every request ({@code max_completion_tokens}).
 *
 * <p>The input estimate is deliberately pessimistic (2 UTF-8 bytes per token where typical code and English
 * are 3-4, plus per-message overhead) and is calibrated upward whenever a response reports more prompt
 * tokens than were estimated. It is an estimate, not a proof: if a provider ever reports more than was
 * reserved, the real figure is charged and the next reservation fails, so the total can be exceeded by at
 * most that one call's under-estimate.
 *
 * <p>There is no configured "unknown usage charge" (that property was deliberately not added in Step 1); the
 * reservation itself is the conservative charge. Not thread-safe by design: one run, one loop.
 */
public final class TokenBudget {

    static final double BYTES_PER_TOKEN = 2.0;
    static final int MESSAGE_OVERHEAD = 8;
    static final int REQUEST_OVERHEAD = 64;
    static final double MAX_CALIBRATION = 8.0;

    public record Reservation(int input, int output) {
        public int total() {
            return input + output;
        }
    }

    private final int maxTotal;
    private final int maxInputPerCall;
    private final int maxOutputPerCall;
    private long spent;
    private double calibration = 1.0;
    private int unknownUsageCalls;
    private int calls;

    public TokenBudget(int maxTotal, int maxInputPerCall, int maxOutputPerCall) {
        if (maxTotal < 1 || maxInputPerCall < 1 || maxOutputPerCall < 1
                || (long) maxInputPerCall + maxOutputPerCall > maxTotal) {
            throw new IllegalArgumentException("invalid token limits");
        }
        this.maxTotal = maxTotal;
        this.maxInputPerCall = maxInputPerCall;
        this.maxOutputPerCall = maxOutputPerCall;
    }

    public static TokenBudget from(AgentProperties p) {
        return new TokenBudget(p.maxTotalTokens(), p.maxInputTokensPerCall(), p.maxOutputTokensPerCall());
    }

    /**
     * Smallest per-run budget a request may ask for (Part 10). Measured, not guessed: the largest first agent
     * call the API accepts (500-character goal, 100 listed files, the real system prompt and tool definitions)
     * estimates 6,774 input tokens; plus the 1,000-token output allowance that is 7,774, so 8,000 is the
     * smallest round budget that can make every accepted first call. V9's chk_agent_runs_token_budget enforces
     * the same lower bound.
     */
    public static final int MIN_RUN_BUDGET = 8_000;

    /** Largest per-run budget (V9 upper bound). */
    public static final int MAX_RUN_BUDGET = 1_000_000;

    /**
     * The budget of one run. {@code runBudget} null = the configured {@code max-total-tokens}; otherwise the run's
     * own budget, never above the configured total. The output allowance is unchanged unless the run is smaller
     * than twice it; the per-call input cap shrinks so that one call always fits the run.
     */
    public static TokenBudget forRun(AgentProperties p, Integer runBudget) {
        if (runBudget == null) {
            return from(p);
        }
        if (runBudget < MIN_RUN_BUDGET || runBudget > MAX_RUN_BUDGET) {
            throw new IllegalArgumentException("run token budget must be between " + MIN_RUN_BUDGET + " and "
                    + MAX_RUN_BUDGET);
        }
        int total = Math.min(runBudget, p.maxTotalTokens());
        int output = Math.min(p.maxOutputTokensPerCall(), total / 2);
        int input = Math.min(p.maxInputTokensPerCall(), total - output);
        return new TokenBudget(total, input, output);
    }

    /** The run's total budget (the limit every reservation is checked against). */
    public int maxTotal() {
        return maxTotal;
    }

    /** Pessimistic input-token estimate for a request of {@code utf8Bytes} bytes in {@code messages} messages. */
    public int estimate(long utf8Bytes, int messages) {
        double tokens = Math.ceil(utf8Bytes / BYTES_PER_TOKEN * calibration)
                + (double) messages * MESSAGE_OVERHEAD + REQUEST_OVERHEAD;
        return (int) Math.min(Integer.MAX_VALUE, tokens);
    }

    /** Whether a request with this input estimate fits the per-call input cap (before considering the total). */
    public boolean fitsInputCap(int inputEstimate) {
        return inputEstimate <= maxInputPerCall;
    }

    /** A reservation for one call, or empty when the call must not be made. */
    public Optional<Reservation> reserve(int inputEstimate) {
        if (inputEstimate < 0 || inputEstimate > maxInputPerCall) {
            return Optional.empty();
        }
        if (spent + inputEstimate + maxOutputPerCall > maxTotal) {
            return Optional.empty();
        }
        return Optional.of(new Reservation(inputEstimate, maxOutputPerCall));
    }

    /**
     * Charges one completed (or failed) call. Reliable usage = prompt and completion counts present and a
     * positive prompt count; anything else charges the whole reservation.
     *
     * @return the tokens charged
     */
    public int settle(Reservation r, Usage usage) {
        calls++;
        int charge;
        Integer prompt = usage == null ? null : usage.getPromptTokens();
        Integer completion = usage == null ? null : usage.getCompletionTokens();
        if (prompt != null && completion != null && prompt > 0 && completion >= 0) {
            charge = prompt + completion;
            if (r.input() > 0 && prompt > r.input()) {
                calibration = Math.min(MAX_CALIBRATION, calibration * ((double) prompt / r.input()));
            }
        } else {
            charge = r.total();
            unknownUsageCalls++;
        }
        spent += charge;
        return charge;
    }

    /** Charges a call whose usage can never be known (the request failed after it may have been billed). */
    public int settleUnknown(Reservation r) {
        return settle(r, null);
    }

    public int spent() {
        return (int) Math.min(Integer.MAX_VALUE, spent);
    }

    public int remaining() {
        return (int) Math.max(0, maxTotal - spent);
    }

    public int maxInputPerCall() {
        return maxInputPerCall;
    }

    public int maxOutputPerCall() {
        return maxOutputPerCall;
    }

    public int unknownUsageCalls() {
        return unknownUsageCalls;
    }

    public int calls() {
        return calls;
    }
}

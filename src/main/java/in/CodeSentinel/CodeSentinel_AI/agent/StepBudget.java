package in.CodeSentinel.CodeSentinel_AI.agent;

import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Run-scoped step budget. One invocation of one agent tool consumes exactly one step, whether it succeeds,
 * fails or is rejected for invalid input. Step numbers are allocated atomically (1, 2, ... max) and are
 * never reused, so concurrent tool calls cannot share a number and no call can run past the limit.
 * There is deliberately no reset: a new run gets a new budget.
 */
public final class StepBudget {

    private final int max;
    private final AtomicInteger used = new AtomicInteger();

    public StepBudget(int max) {
        if (max < 1 || max > AgentProperties.ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException(
                    "Step budget must be between 1 and " + AgentProperties.ABSOLUTE_MAX_STEPS + " (was " + max + ").");
        }
        this.max = max;
    }

    /**
     * Budget for one run: {@code requested} steps, or the configured default when null. A request above the
     * configured hard maximum is refused rather than clamped.
     */
    public static StepBudget forRun(AgentProperties props, Integer requested) {
        int steps = requested == null ? props.defaultMaxSteps() : requested;
        if (steps < 1 || steps > props.hardMaxSteps()) {
            throw new IllegalArgumentException(
                    "Requested steps must be between 1 and " + props.hardMaxSteps() + ".");
        }
        return new StepBudget(steps);
    }

    /** The next step number, or empty once every step has been allocated. Never exceeds {@link #max()}. */
    public OptionalInt tryAcquire() {
        int previous = used.getAndUpdate(u -> u < max ? u + 1 : u);
        return previous < max ? OptionalInt.of(previous + 1) : OptionalInt.empty();
    }

    public int max() {
        return max;
    }

    public int used() {
        return used.get();
    }

    public int remaining() {
        return max - used.get();
    }

    public boolean exhausted() {
        return used.get() >= max;
    }
}

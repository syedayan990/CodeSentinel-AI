package in.CodeSentinel.CodeSentinel_AI.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.config.MeterFilter;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Part 12: bounds the cardinality of the {@code user} tag on CodeSentinel meters.
 *
 * <p>The first {@code maxValues} distinct user ids keep their own series; every later user id is reported as
 * {@value CodeSentinelMetrics#OTHER}. Micrometer's {@code MeterFilter.maximumAllowableTags} is not used because it
 * denies (drops) the new meters instead of mapping them, which would lose their cost.
 *
 * <p>Applies only to meters named {@code codesentinel.*} that carry a {@code user} tag. The values
 * {@code other} and {@code unknown} are never counted against the cap. Thread-safe.
 */
public final class UserTagLimiter implements MeterFilter {

    private final int maxValues;
    private final Set<String> admitted = ConcurrentHashMap.newKeySet();

    public UserTagLimiter(int maxValues) {
        if (maxValues < 1) {
            throw new IllegalArgumentException("maxValues must be positive");
        }
        this.maxValues = maxValues;
    }

    @Override
    public Meter.Id map(Meter.Id id) {
        if (!id.getName().startsWith(CodeSentinelMetrics.PREFIX)) {
            return id;
        }
        String user = id.getTag(CodeSentinelMetrics.USER_TAG);
        if (user == null || CodeSentinelMetrics.OTHER.equals(user) || CodeSentinelMetrics.UNKNOWN.equals(user)) {
            return id;
        }
        if (admit(user)) {
            return id;
        }
        // Tags.and replaces the value of an existing key
        return id.replaceTags(Tags.of(id.getTagsAsIterable()).and(CodeSentinelMetrics.USER_TAG, CodeSentinelMetrics.OTHER));
    }

    private boolean admit(String user) {
        if (admitted.contains(user)) {
            return true;
        }
        synchronized (admitted) {
            if (admitted.contains(user)) {
                return true;
            }
            if (admitted.size() < maxValues) {
                admitted.add(user);
                return true;
            }
            return false;
        }
    }

    /** Distinct user values currently admitted (for tests). */
    int admittedCount() {
        return admitted.size();
    }
}

package in.CodeSentinel.CodeSentinel_AI.guard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Cleans repository text before a model sees it, and remembers what that text contained.
 *
 * <p>{@link #clean} (pure): invisible Unicode removed ({@link HiddenText}), credentials masked
 * ({@link SecretScanner}), instruction-like text detected ({@link InjectionDetector}). Instruction-like text is
 * NOT removed: it stays visible as data, so a review can still report it.
 *
 * <p>A tracker belongs to one run. Every {@link #inspect} adds {@link TaintLabel#UNTRUSTED_REPO_CONTENT}
 * plus what was found; new labels are handed to the {@link Sink} (the run's row in the database), so a later
 * write action based on this run knows it is tainted.
 *
 * <p>Thread-safe and fail-closed: if taint persistence fails, processing is stopped rather than allowing
 * repository content to reach the model without its security metadata being stored.
 */
public final class TaintTracker {

    private static final Logger log = LoggerFactory.getLogger(TaintTracker.class);

    @FunctionalInterface
    public interface Sink {
        void record(Set<TaintLabel> labels);
    }

    /**
     * Cleaned text plus information about what was found in it.
     */
    public record Cleaned(
            String text,
            int secretsMasked,
            boolean hiddenText,
            Set<InjectionDetector.Category> injection
    ) {

        public Cleaned {
            if (secretsMasked < 0) {
                throw new IllegalArgumentException("secretsMasked must not be negative");
            }

            injection = Set.copyOf(
                    Objects.requireNonNull(injection, "injection must not be null")
            );
        }

        /**
         * Converts detected characteristics into persistent run taint labels.
         */
        public Set<TaintLabel> labels() {
            EnumSet<TaintLabel> result = EnumSet.of(
                    TaintLabel.UNTRUSTED_REPO_CONTENT
            );

            if (secretsMasked > 0) {
                result.add(TaintLabel.SECRET_MASKED);
            }

            if (hiddenText) {
                result.add(TaintLabel.HIDDEN_TEXT);
            }

            if (!injection.isEmpty()) {
                result.add(TaintLabel.INJECTION_SUSPECTED);
            }

            return Set.copyOf(result);
        }
    }

    private final Set<TaintLabel> labels = EnumSet.noneOf(TaintLabel.class);

    /**
     * Null sink means in-memory mode only.
     * A persistent tracker must always have a valid sink.
     */
    private final Sink sink;

    private TaintTracker(Sink sink) {
        this.sink = sink;
    }

    /**
     * Creates a tracker that keeps labels in memory only.
     * <p>
     * Intended for tests and code paths without a persistent run row.
     */
    public static TaintTracker inMemory() {
        return new TaintTracker(null);
    }

    /**
     * Creates a tracker that persists new labels using the supplied sink.
     * <p>
     * The sink is mandatory: a caller must not accidentally create an
     * in-memory tracker when persistent security metadata is required.
     */
    public static TaintTracker persisting(Sink sink) {
        return new TaintTracker(
                Objects.requireNonNull(sink, "persistent taint sink must not be null")
        );
    }

    /**
     * Cleans repository text without changing tracker state.
     * <p>
     * Processing order:
     * 1. Detect invisible Unicode.
     * 2. Remove invisible formatting and replace hidden tag characters.
     * 3. Detect instruction-like content in the original text.
     * 4. Mask credentials in the cleaned text.
     */
    public static Cleaned clean(String text) {
        if (text == null || text.isEmpty()) {
            return new Cleaned(text, 0, false, Set.of());
        }

        boolean hidden = HiddenText.containsAny(text);

        String visible = hidden
                ? HiddenText.strip(text)
                : text;

        // Detect against original text so cleaning does not erase evidence.
        Set<InjectionDetector.Category> injection =
                InjectionDetector.instructionLike(text);

        // Mask credentials before the model receives the content.
        SecretScanner.Result masked = SecretScanner.scan(visible);

        return new Cleaned(
                masked.text(),
                masked.masked(),
                hidden,
                injection
        );
    }

    /**
     * Cleans repository text for the model and records what it contained.
     * <p>
     * If persistence fails, this method throws and does not return text
     * to the caller. This prevents untracked repository content from
     * continuing towards the model.
     */
    public String inspect(String repositoryText) {
        Cleaned cleaned = clean(repositoryText);

        add(cleaned.labels());

        return cleaned.text();
    }

    /**
     * Adds newly discovered labels.
     * <p>
     * Persistent labels are written before they are added to in-memory state.
     * If the sink fails, an exception propagates and the tracker does not
     * treat those labels as successfully recorded.
     * <p>
     * The synchronized persistence sequence also prevents concurrent calls
     * from racing and incorrectly skipping a label.
     */
    public void add(Collection<TaintLabel> more) {
        Objects.requireNonNull(more, "taint labels must not be null");

        EnumSet<TaintLabel> requested =
                EnumSet.noneOf(TaintLabel.class);

        for (TaintLabel label : more) {
            requested.add(
                    Objects.requireNonNull(label, "taint label must not be null")
            );
        }

        if (requested.isEmpty()) {
            return;
        }

        synchronized (this) {

            // Work out which labels are genuinely new.
            EnumSet<TaintLabel> added =
                    EnumSet.copyOf(requested);

            added.removeAll(labels);

            if (added.isEmpty()) {
                return;
            }

            // Give the sink an immutable snapshot.
            Set<TaintLabel> toPersist = Collections.unmodifiableSet(
                    EnumSet.copyOf(added)
            );

            // Persistent mode: database write must succeed first.
            if (sink != null) {
                try {
                    sink.record(toPersist);

                } catch (RuntimeException e) {
                    log.error(
                            "Taint labels could not be stored; refusing to continue: {}",
                            e.getClass().getSimpleName()
                    );

                    throw new IllegalStateException(
                            "Unable to persist taint labels; refusing to continue",
                            e
                    );
                }
            }

            // Update in-memory state only after successful persistence.
            labels.addAll(added);
        }
    }

    /**
     * Returns an immutable snapshot of all labels discovered by this tracker.
     */
    public synchronized Set<TaintLabel> labels() {
        return Set.copyOf(labels);
    }
}
package io.github.syedayan990.codesentinel.eval.answer.checkpoint;

import java.util.Map;

/** Attempt-aware key of one evaluation unit execution. */
public record EvalKey(String questionId, int repetition, String mode, int attempt) {

    public EvalKey {
        if (questionId == null || questionId.isBlank()) {
            throw new IllegalArgumentException("questionId is required");
        }
        if (repetition < 1 || attempt < 1) {
            throw new IllegalArgumentException("repetition and attempt are 1-based");
        }
        if (!"BLOCKING".equals(mode) && !"STREAM".equals(mode)) {
            throw new IllegalArgumentException("mode must be BLOCKING or STREAM");
        }
    }

    /** The unit, ignoring attempt: (questionId, repetition, mode). */
    public Unit unit() {
        return new Unit(questionId, repetition, mode);
    }

    public EvalKey nextAttempt() {
        return new EvalKey(questionId, repetition, mode, attempt + 1);
    }

    public record Unit(String questionId, int repetition, String mode) {
        public EvalKey attempt(int attempt) {
            return new EvalKey(questionId, repetition, mode, attempt);
        }
    }

    public static EvalKey fromEvent(Map<String, Object> e) {
        return new EvalKey(
                (String) e.get("questionId"),
                ((java.math.BigDecimal) e.get("repetition")).intValueExact(),
                (String) e.get("mode"),
                ((java.math.BigDecimal) e.get("attempt")).intValueExact());
    }
}

package in.CodeSentinel.CodeSentinel_AI.rag.api;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Bean Validation constraints on ChatRequest (no Spring context). */
class ChatRequestValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void init() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void close() {
        factory.close();
    }

    private static Set<String> invalidFields(ChatRequest r) {
        return validator.validate(r).stream()
                .map(ConstraintViolation::getPropertyPath)
                .map(Object::toString)
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void validRequestHasNoViolations() {
        assertThat(validator.validate(new ChatRequest(1L, "How are refunds handled?"))).isEmpty();
    }

    @Test
    void missingRepoId() {
        assertThat(invalidFields(new ChatRequest(null, "How are refunds handled?"))).containsExactly("repoId");
    }

    @Test
    void nullBlankAndEmptyQuestion() {
        assertThat(invalidFields(new ChatRequest(1L, null))).containsExactly("question");
        assertThat(invalidFields(new ChatRequest(1L, ""))).containsExactly("question");
        assertThat(invalidFields(new ChatRequest(1L, "     "))).containsExactly("question");
    }

    @Test
    void questionLengthBoundaries() {
        assertThat(invalidFields(new ChatRequest(1L, "ab"))).containsExactly("question");
        assertThat(invalidFields(new ChatRequest(1L, "abc"))).isEmpty();
        assertThat(invalidFields(new ChatRequest(1L, "x".repeat(2000)))).isEmpty();
        assertThat(invalidFields(new ChatRequest(1L, "x".repeat(2001)))).containsExactly("question");
    }

    @Test
    void bothFieldsInvalidReportsBoth() {
        assertThat(invalidFields(new ChatRequest(null, "a"))).containsExactlyInAnyOrder("repoId", "question");
    }

    // ---- answer-policy fix issue 8: optional history of at most 3 turns ----------------------

    private static HistoryTurn turn(String q, String a) {
        return new HistoryTurn(q, a);
    }

    @Test
    void historyIsOptionalAndDefaultsToEmpty() {
        ChatRequest r = new ChatRequest(1L, "isko detail me batao", null);
        assertThat(r.history()).isEmpty();
        assertThat(validator.validate(r)).isEmpty();
        assertThat(new ChatRequest(1L, "How are refunds handled?").history()).isEmpty();
    }

    @Test
    void upToThreeValidTurnsAreAccepted() {
        assertThat(invalidFields(new ChatRequest(1L, "isko detail me batao", List.of(
                turn("explain this repo", "It is a shop [1]."),
                turn("x".repeat(2000), "y".repeat(4000)),
                turn("abc", null))))).isEmpty();
    }

    @Test
    void moreThanThreeTurnsAreRejected() {
        List<HistoryTurn> four = List.of(turn("a1", "b"), turn("a2", "b"), turn("a3", "b"), turn("a4", "b"));
        assertThat(invalidFields(new ChatRequest(1L, "follow up?", four))).containsExactly("history");
    }

    @Test
    void eachTurnIsValidated() {
        assertThat(invalidFields(new ChatRequest(1L, "follow up?", List.of(turn("x".repeat(2001), "a")))))
                .containsExactly("history[0].question");
        assertThat(invalidFields(new ChatRequest(1L, "follow up?", List.of(turn("q", "y".repeat(4001))))))
                .containsExactly("history[0].answer");
        assertThat(invalidFields(new ChatRequest(1L, "follow up?", List.of(turn(" ", "a")))))
                .containsExactly("history[0].question");
        assertThat(invalidFields(new ChatRequest(1L, "follow up?", java.util.Arrays.asList(turn("q", "a"), null))))
                .containsExactly("history[1].<list element>");
    }
}

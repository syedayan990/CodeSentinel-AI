package in.CodeSentinel.CodeSentinel_AI.rag.api;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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
}

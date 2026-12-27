package in.CodeSentinel.CodeSentinel_AI.rag.api;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Part 10 Phase 1: {@code answeredBy} on {@link ChatAnswer} and {@link RagStreamEvent.Done}. The pre-Part-10
 * constructors keep working and derive the route; JSON gains exactly one field and old JSON still reads.
 */
class AnsweredByTest {

    private final JsonMapper json = JsonMapper.builder().build();

    private static final List<String> PRE_PART10_CHAT_FIELDS = List.of("answer", "found", "grounded", "citations",
            "llmCalled", "model", "usage", "retrieval", "latencyMs");
    private static final List<String> PRE_PART10_DONE_FIELDS = List.of("found", "grounded", "citations", "usage",
            "model", "latencyMs", "answer");

    private static ChatAnswer legacy(boolean llmCalled) {
        return new ChatAnswer("Refunds use apply [1].", true, true, List.of(), llmCalled, "gpt-test",
                new UsageInfo(10, 5, 15), new RetrievalStats(2, 1, 2, 0.2), 42);
    }

    private List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.properties().forEach(e -> names.add(e.getKey()));
        return names;
    }

    // ------------------------------------------------------------------ ChatAnswer

    @Test
    void theNineArgumentConstructorDerivesTheRouteFromLlmCalled() {
        assertThat(legacy(true).answeredBy()).isEqualTo(ChatAnswer.BY_LLM).isEqualTo("llm");
        assertThat(legacy(false).answeredBy()).isEqualTo(ChatAnswer.BY_NOT_FOUND_GATE).isEqualTo("not_found_gate");
        // every pre-Part-10 component is unchanged
        ChatAnswer a = legacy(true);
        assertThat(a.answer()).isEqualTo("Refunds use apply [1].");
        assertThat(a.found()).isTrue();
        assertThat(a.grounded()).isTrue();
        assertThat(a.llmCalled()).isTrue();
        assertThat(a.model()).isEqualTo("gpt-test");
        assertThat(a.usage()).isEqualTo(new UsageInfo(10, 5, 15));
        assertThat(a.retrieval()).isEqualTo(new RetrievalStats(2, 1, 2, 0.2));
        assertThat(a.latencyMs()).isEqualTo(42);
        assertThat(a.citations()).isEmpty();
    }

    @Test
    void anExplicitRouteIsKeptAndANullOrBlankOneIsDerived() {
        assertThat(new ChatAnswer("x", true, true, null, false, null, null, null, 1, "not_found_gate").answeredBy())
                .isEqualTo("not_found_gate");
        assertThat(new ChatAnswer("x", true, true, null, true, null, null, null, 1, null).answeredBy())
                .isEqualTo("llm");
        assertThat(new ChatAnswer("x", true, true, null, false, null, null, null, 1, "  ").answeredBy())
                .isEqualTo("not_found_gate");
        assertThat(new ChatAnswer("x", true, true, null, true, null, null, null, 1, null).citations()).isEmpty();
        // equal answers built either way are equal records
        assertThat(legacy(true)).isEqualTo(new ChatAnswer("Refunds use apply [1].", true, true, List.of(), true,
                "gpt-test", new UsageInfo(10, 5, 15), new RetrievalStats(2, 1, 2, 0.2), 42, "llm"));
    }

    @Test
    void chatAnswerJsonAddsOnlyTheAnsweredByFieldAndKeepsEveryExistingValue() {
        JsonNode node = json.readTree(json.writeValueAsString(legacy(true)));

        List<String> expected = new ArrayList<>(PRE_PART10_CHAT_FIELDS);
        expected.add("answeredBy");
        expected.add("truncated");      // answer-policy fix issue 7: the only other additive field
        expected.add("suggestions");    // Phase H: follow-up suggestions (additive)
        assertThat(fields(node)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(node.get("truncated").asBoolean()).isFalse();
        assertThat(node.get("answeredBy").asString()).isEqualTo("llm");
        assertThat(node.get("answer").asString()).isEqualTo("Refunds use apply [1].");
        assertThat(node.get("llmCalled").asBoolean()).isTrue();
        assertThat(node.get("latencyMs").asLong()).isEqualTo(42);
        assertThat(node.get("usage").get("totalTokens").asInt()).isEqualTo(15);

        assertThat(json.readTree(json.writeValueAsString(legacy(false))).get("answeredBy").asString())
                .isEqualTo("not_found_gate");
    }

    @Test
    void chatAnswerJsonWithoutTheFieldStillReadsAndRoundTrips() {
        String preJson = """
                {"answer":"a","found":false,"grounded":false,"citations":[],"llmCalled":false,"model":null,
                 "usage":null,"retrieval":null,"latencyMs":7}
                """;
        ChatAnswer read = json.readValue(preJson, ChatAnswer.class);
        assertThat(read.answeredBy()).isEqualTo("not_found_gate");
        assertThat(read.latencyMs()).isEqualTo(7);
        assertThat(read.truncated()).as("JSON from before issue 7 reads as not truncated").isFalse();

        ChatAnswer original = legacy(true);
        assertThat(json.readValue(json.writeValueAsString(original), ChatAnswer.class)).isEqualTo(original);
    }

    // ------------------------------------------------------------------ RagStreamEvent.Done

    @Test
    void theSevenArgumentDoneConstructorStillWorksWithoutARoute() {
        RagStreamEvent.Done d = new RagStreamEvent.Done(true, true, null, null, "gpt-test", 5, "Refunds [1]");
        assertThat(d.answeredBy()).isNull();
        assertThat(d.citations()).isEmpty();
        assertThat(d.answer()).isEqualTo("Refunds [1]");
        assertThat(d).isEqualTo(new RagStreamEvent.Done(true, true, List.of(), null, "gpt-test", 5, "Refunds [1]",
                null));
    }

    @Test
    void doneOfCarriesTheRouteOfTheAnswer() {
        assertThat(RagStreamEvent.Done.of(legacy(true)).answeredBy()).isEqualTo("llm");
        assertThat(RagStreamEvent.Done.of(legacy(false)).answeredBy()).isEqualTo("not_found_gate");
        RagStreamEvent.Done d = RagStreamEvent.Done.of(legacy(true));
        assertThat(d.answer()).isEqualTo("Refunds use apply [1].");
        assertThat(d.usage()).isEqualTo(new UsageInfo(10, 5, 15));
        assertThat(d.latencyMs()).isEqualTo(42);
    }

    @Test
    void doneJsonAddsOnlyTheAnsweredByField() {
        JsonNode node = json.readTree(json.writeValueAsString(RagStreamEvent.Done.of(legacy(false))));
        List<String> expected = new ArrayList<>(PRE_PART10_DONE_FIELDS);
        expected.add("answeredBy");
        expected.add("truncated");      // answer-policy fix issue 7: the only other additive field
        expected.add("suggestions");    // Phase H: follow-up suggestions (additive)
        assertThat(fields(node)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(node.get("truncated").asBoolean()).isFalse();
        assertThat(node.get("answeredBy").asString()).isEqualTo("not_found_gate");
        assertThat(node.get("found").asBoolean()).isTrue();
        assertThat(node.get("answer").asString()).isEqualTo("Refunds use apply [1].");
    }
}

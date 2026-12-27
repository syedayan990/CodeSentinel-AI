package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Answer-policy fix issue 4: deterministic overview-intent detection, English and Hinglish. */
class QuestionIntentTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "explain this repo",
            "Explain this repository",
            "what does this project do?",
            "What does the application do",
            "what is this project about?",
            "what is this repo?",
            "project kya karta hai",
            "ye project kya karta hai?",
            "Ye app kya karti hai",
            "is repo ko samjhao",
            "iss project ko explain karo",
            "is project ke bare me batao",
            "architecture samjhao",
            "give me an overview of the codebase",
            "overview",
            "summary of this repo",
            "summarize the project",
            "project structure kya hai?",
            "explain the folder structure",
            "how is the project structured?",
            "ye app kaise kaam karta hai?",
            "project kaise kaam karta hai",
            "tech stack kya hai?",
            "What is the tech stack",
            "dependencies kaun si use ho rahi hain?",
            "kaunse libraries use ho rahi hain",
            "kaunsa database use hota hai?",
            "which database does it use?",
            "what frameworks are used?",
            "high-level architecture of the system",
            "REST endpoints kaun kaun se hain?",
            "list all the API endpoints",
            "README me setup kaise likha hai?",
            "how do I run this project?",
            "overall flow of the application"
    })
    void overviewQuestions(String question) {
        assertThat(QuestionIntent.isOverview(question)).as(question).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "how does `PetValidator` validate?",
            "how does PetValidator validate?",
            "where is OwnerController defined?",
            "what does processFindForm do?",
            "OwnerController kya karta hai?",
            "explain OwnerRepository.findByLastName",
            "is validation done in PetValidator?",
            "login kaise kaam karta hai?",
            "why is the refund rejected when the amount is zero?",
            "aaj mausam kaisa hai?",
            "what is the capital of France?",
            "how is the password validated?",
            "which method saves the owner?",
            "what does the save method return?",
            "how are pets stored in the database table?",
            "what happens when the form has errors?",
            "fix the bug in the vet list",
            "where is the error handling for 404?",
            "describe the Owner entity",
            "what does this method do?",
            "PetController me kaunsi validation hai?",
            "which endpoint handles login?"
    })
    void specificOrUnrelatedQuestions(String question) {
        assertThat(QuestionIntent.isOverview(question)).as(question).isFalse();
    }

    @Test
    void blankAndNullAreNotOverview() {
        assertThat(QuestionIntent.isOverview(null)).isFalse();
        assertThat(QuestionIntent.isOverview("  ")).isFalse();
    }

    // ------------------------------------------------------------------ Phase H: answer-shape type

    @ParameterizedTest
    @ValueSource(strings = {
            "what is in this repo",                       // live question 1 (an isOverview phrase since Phase H)
            "explain this repo",
            "ye project kya karta hai?",
            "architecture samjhao",
            "What is the tech stack",
            "give me an overview of the codebase",
            "is repo me kya hai?",
            "how is the project structured?",
            "project kaise kaam karta hai",
            "kaunsa database use hota hai?",
            "summarize the project",
            "what does this repository contain"
    })
    void overviewShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.OVERVIEW);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "request gateway se analytics tak kaise jaati hai?",   // live question 3
            "how does login work?",
            "How does the rate limiter work",
            "login kaise kaam karta hai?",
            "payment kaise process hota hai",
            "explain the request flow",
            "login flow samjhao",
            "what happens when a request is rejected?",
            "token refresh ke steps batao",
            "step by step explain how an order is placed",
            "how do events get to kafka?",
            "end to end flow of the app"
    })
    void flowShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.FLOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "isme grafana ka use kiya hai kya? agr ha to kyu kiya hai?",   // live question 2
            "why is redis used?",
            "Why do we need the circuit breaker",
            "kafka kyu use kiya hai?",
            "prometheus kyun hai isme",
            "purpose of the outbox table",
            "what is the reason for the retry policy",
            "redis ka kya fayda hai?",
            "grafana kis liye hai?",
            "what is the gateway used for",
            "reason behind using flyway"
    })
    void whyShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.WHY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "kaunse services compose.yaml me hain?",      // live question 4
            "which endpoints are there?",                 // isOverview (list vocabulary): LIST shape, overview retrieval
            "REST endpoints kaun kaun se hain?",
            "kaunse dependencies use ho rahi hain",
            "list all controllers",
            "kitne services hain?",
            "how many tables are there",
            "which services are defined in docker compose",
            "what routes does the api expose",
            "show all the entities",
            "kaun kaun se topics hain kafka me"
    })
    void listShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.LIST);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "what is in this repo",
            "What is in this repository?",
            "what's inside the project",
            "so what all is in this codebase?",
            "what does this repo contain",
            "what does the project include?",
            "what does this application consist of",
            "is repo me kya hai?",
            "iss project mein kya kya hai",
            "ye app me kya hai",
            "isme kya hai",
            "isme kya kya hai?"
    })
    void wholeRepositoryWordingIsAnOverviewForRetrievalToo(String question) {
        // Phase H decision 1: isOverview itself (retrieval + gate), not only the answer shape
        assertThat(QuestionIntent.isOverview(question)).as(question).isTrue();
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.OVERVIEW);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "what is in the OrderService class",
            "what does validateToken contain",
            "is file me kya hai: SecurityConfig.java",
            "what is in the app config",
            "what does the app have for caching?",
            "what is in application.yml",
            "what does the pom.xml contain",
            "is class me kya hai: OwnerController",
            "isme kya hai OrderService me",
            "what is in the login method",
            "what does the Order entity contain?",
            "is method me kya hota hai: processFindForm",
            "what is in the docker compose file",
            "what does this function contain"
    })
    void specificQuestionsWithWholeLookingWordsAreNotOverview(String question) {
        assertThat(QuestionIntent.isOverview(question)).as(question).isFalse();
    }

    @Test
    void listVocabularyKeepsOverviewRetrieval() {
        // decision 1: only the presentation changes; retrieval and the gate still see an overview question
        assertThat(QuestionIntent.isOverview("which endpoints are there?")).isTrue();
        assertThat(QuestionIntent.type("which endpoints are there?")).isEqualTo(QuestionIntent.Type.LIST);
        assertThat(QuestionIntent.isOverview("dependencies kaun si use ho rahi hain?")).isTrue();
        assertThat(QuestionIntent.type("dependencies kaun si use ho rahi hain?")).isEqualTo(QuestionIntent.Type.LIST);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "kafka kahan configure hai?",                 // live question 5
            "where is the JWT validated?",
            "Where is OrderController?",
            "rate limit kahan set hota hai",
            "which file has the security config",
            "jwt secret kidhar hai?",
            "where are the docker files",
            "in which class is the cache key built",
            "locate the webhook handler",
            "find the retry config",
            "kis file me database url hai?"
    })
    void lookupShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.LOOKUP);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "what does validateToken return?",
            "is the password hashed?",
            "does the app use https?",
            "explain OrderController",
            "PetValidator kya karta hai?",
            "what is the timeout of the http client",
            "is caching enabled",
            "tell me about the Owner entity",
            "what driver version is set in pom.xml",
            "does the gateway check api keys",
            "rate limit ka default value kya hai?",
            "what does the GitHubClient do",
            "is there any test for the parser",
            "hello"
    })
    void generalShape(String question) {
        assertThat(QuestionIntent.type(question)).as(question).isEqualTo(QuestionIntent.Type.GENERAL);
    }

    @Test
    void nullIsGeneral() {
        assertThat(QuestionIntent.type(null)).isEqualTo(QuestionIntent.Type.GENERAL);
    }

    @Test
    void priorityResolvesOverlaps() {
        // FLOW beats WHY: "how ... work" with "why" later
        assertThat(QuestionIntent.type("how does the cache work and why")).isEqualTo(QuestionIntent.Type.FLOW);
        // WHY beats LIST and LOOKUP
        assertThat(QuestionIntent.type("why are there so many services and where are they"))
                .isEqualTo(QuestionIntent.Type.WHY);
        // LIST beats LOOKUP
        assertThat(QuestionIntent.type("list all endpoints and where they are"))
                .isEqualTo(QuestionIntent.Type.LIST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"isme grafana ka use kiya hai kya?", "kafka kahan configure hai?", "ye project kya karta hai",
            "login flow samjhao", "kitne services hain"})
    void hinglishMarkers(String question) {
        assertThat(QuestionIntent.isHinglish(question)).as(question).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"what is in this repo", "Where is OrderController?", "why is redis used?",
            "list all controllers", "how does login work?"})
    void englishHasNoHinglishMarkers(String question) {
        assertThat(QuestionIntent.isHinglish(question)).as(question).isFalse();
    }

    @Test
    void normalisationHandlesCaseWidthAndSpacing() {
        assertThat(QuestionIntent.isOverview("  EXPLAIN   THIS\tREPO  ")).isTrue();
        assertThat(QuestionIntent.isOverview("ｅｘｐｌａｉｎ this repo")).isTrue();   // full-width letters (NFKC)
    }
}

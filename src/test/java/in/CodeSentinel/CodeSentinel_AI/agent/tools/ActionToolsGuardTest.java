package in.CodeSentinel.CodeSentinel_AI.agent.tools;

import in.CodeSentinel.CodeSentinel_AI.action.ActionContentGuard;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunRepository;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentStepStatus;
import in.CodeSentinel.CodeSentinel_AI.agent.StepBudget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Part 9 Step 4: proposals with invisible Unicode or credentials are REFUSED (never silently rewritten), hidden
 * text is checked before secrets, and the Part 8 title/body validation is unchanged. All values are fake.
 */
class ActionToolsGuardTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000c7");
    private static final String W = "host:1:abcd1234";
    private static final int PR = 3;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ZERO_WIDTH = "​";
    private static final String BIDI = "‮";
    private static final String TAG = new String(Character.toChars(0xE0041));
    private static final String FAKE_TOKEN = "ghp_" + "a1B2c3D4e5".repeat(4);

    private AgentRunRepository runs;
    private final AtomicLong stepIds = new AtomicLong(300);

    @BeforeEach
    void setUp() {
        runs = mock(AgentRunRepository.class);
        when(runs.startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap()))
                .thenAnswer(i -> stepIds.incrementAndGet());
    }

    private ActionTools tools() {
        return new ActionTools(new ActionTools.Context(7L, RUN, W, "o/r", PR), new StepBudget(4), runs, JSON, 200, 6_000);
    }

    private static String errorOf(String out) {
        assertThat(out).contains("\"status\":\"ERROR\"");
        return JSON.readTree(out).get("error").asString();
    }

    @Test
    void hiddenTextInAnIssueTitleOrBodyIsRefused() {
        for (String[] proposal : List.of(
                new String[]{"Bug" + ZERO_WIDTH + " in A", "Plain body."},
                new String[]{"Bug in A", "Body " + BIDI + "reversed"},
                new String[]{"Bug in A", "Body " + TAG + " tagged"},
                new String[]{ZERO_WIDTH + "Bug in A", "Plain body."})) {
            ActionTools t = tools();
            assertThat(errorOf(t.createIssue(proposal[0], proposal[1])))
                    .isEqualTo(AgentErrorCode.HIDDEN_TEXT_IN_CONTENT.name());
            assertThat(t.draft()).isEmpty();
        }
        verify(runs, org.mockito.Mockito.atLeastOnce()).completeStep(anyLong(), eq(RUN), eq(W),
                eq(AgentStepStatus.REJECTED), any(), eq(AgentErrorCode.HIDDEN_TEXT_IN_CONTENT), anyLong());
    }

    @Test
    void hiddenTextInAPrCommentIsRefused() {
        ActionTools t = tools();
        assertThat(errorOf(t.commentOnPr(PR, "Please" + ZERO_WIDTH + " add a test.")))
                .isEqualTo(AgentErrorCode.HIDDEN_TEXT_IN_CONTENT.name());
        assertThat(t.draft()).isEmpty();
    }

    @Test
    void hiddenTextIsCheckedBeforeSecrets() {
        ActionTools t = tools();
        assertThat(errorOf(t.createIssue("Leak", "token " + FAKE_TOKEN + ZERO_WIDTH)))
                .isEqualTo(AgentErrorCode.HIDDEN_TEXT_IN_CONTENT.name());
        assertThat(errorOf(tools().commentOnPr(PR, "token " + FAKE_TOKEN + ZERO_WIDTH)))
                .isEqualTo(AgentErrorCode.HIDDEN_TEXT_IN_CONTENT.name());
    }

    @Test
    void secretsAreStillRefusedWithTheirOwnCode() {
        assertThat(errorOf(tools().createIssue("Leak", "token " + FAKE_TOKEN)))
                .isEqualTo(AgentErrorCode.SECRET_IN_CONTENT.name());
        assertThat(errorOf(tools().commentOnPr(PR, "password = \"Sup3rSecretValue!\"")))
                .isEqualTo(AgentErrorCode.SECRET_IN_CONTENT.name());
    }

    @Test
    void part8TitleAndBodyValidationIsUnchanged() {
        assertThat(errorOf(tools().createIssue("   ", "Body"))).isEqualTo(AgentErrorCode.INVALID_TITLE.name());
        assertThat(errorOf(tools().createIssue("a".repeat(201), "Body"))).isEqualTo(AgentErrorCode.INVALID_TITLE.name());
        assertThat(errorOf(tools().createIssue("Title\nsecond line", "Body")))
                .isEqualTo(AgentErrorCode.INVALID_TITLE.name());
        assertThat(errorOf(tools().createIssue("Title", " "))).isEqualTo(AgentErrorCode.INVALID_BODY.name());
        assertThat(errorOf(tools().createIssue("Title", "b".repeat(6_001)))).isEqualTo(AgentErrorCode.INVALID_BODY.name());
        assertThat(errorOf(tools().commentOnPr(PR + 1, "Body"))).isEqualTo(AgentErrorCode.WRONG_PR.name());

        ActionTools ok = tools();
        assertThat(ok.createIssue("Division by zero in A", "Line 2 divides by zero.")).contains("PROPOSED");
        assertThat(ok.draft()).isPresent();
    }

    @Test
    void theContentGuardKeepsAllPart8DetectionsAndAddsTheSharedScanner() {
        for (String secret : List.of(
                // Part 8 patterns
                "ghp_" + "a1B2c3D4e5".repeat(4), "github_pat_" + "11ABCDEFG0_" + "x".repeat(20),
                "sk-" + "abcdefghijklmnopqrstuvwx", "AKIA" + "ABCDEFGHIJ234567", "ASIA" + "0123456789ABCDEF",
                "-----BEGIN PRIVATE KEY-----", "-----BEGIN OPENSSH PRIVATE KEY-----",
                "-----BEGIN PGP PRIVATE KEY BLOCK-----",
                // added by the shared SecretScanner
                "AIza" + "B".repeat(35), "xoxb-" + "1234567890-abcdef", "postgres://app:Sup3rS3cret@db.internal/x",
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
                "api_key = \"Zx9vB7nQ2mL4kP8w\"")) {
            assertThat(ActionContentGuard.containsSecret(secret)).as(secret).isTrue();
        }
        for (String ordinary : List.of("", "Rotate the GitHub token and read it from an environment variable.",
                "The `token` parameter is logged in AuthFilter.java line 42; mask it before logging.",
                "-----BEGIN PUBLIC KEY----- is fine to commit.")) {
            assertThat(ActionContentGuard.containsSecret(ordinary)).as(ordinary).isFalse();
        }
        assertThat(ActionContentGuard.containsSecret(null)).isFalse();

        assertThat(ActionContentGuard.containsHiddenText("a" + ZERO_WIDTH + "b")).isTrue();
        assertThat(ActionContentGuard.containsHiddenText("a" + BIDI + "b")).isTrue();
        assertThat(ActionContentGuard.containsHiddenText("a" + TAG + "b")).isTrue();
        assertThat(ActionContentGuard.containsHiddenText("plain text, émojis 🙂 and ünïcödé")).isFalse();
        assertThat(ActionContentGuard.containsHiddenText(null)).isFalse();
    }
}

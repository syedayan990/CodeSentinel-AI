package in.CodeSentinel.CodeSentinel_AI.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Step 3: run statuses, error codes, input guards and the step budget (pure, offline). */
class AgentGuardsTest {

    // ------------------------------------------------------------------ statuses

    @Test
    void runStatusesMatchV7AndOnlyActiveStatesAreNonTerminal() {
        assertThat(AgentRunStatus.values()).extracting(Enum::name).containsExactly(
                "QUEUED", "RUNNING", "COMPLETED", "INCOMPLETE", "STEP_LIMIT_REACHED", "BUDGET_EXCEEDED", "FAILED",
                "WAITING_APPROVAL", "EXECUTING", "CANCELLED");
        Set<AgentRunStatus> nonTerminal = EnumSet.of(AgentRunStatus.QUEUED, AgentRunStatus.RUNNING,
                AgentRunStatus.WAITING_APPROVAL, AgentRunStatus.EXECUTING);
        for (AgentRunStatus s : AgentRunStatus.values()) {
            assertThat(s.terminal()).as(s.name()).isEqualTo(!nonTerminal.contains(s));
        }
        assertThat(AgentRunStatus.INCOMPLETE.terminal()).isTrue();
        assertThat(AgentRunStatus.CANCELLED.terminal()).isTrue();
    }

    @Test
    void stepStatusesMatchV5() {
        assertThat(AgentStepStatus.values()).extracting(Enum::name)
                .containsExactly("STARTED", "OK", "ERROR", "REJECTED", "INTERRUPTED");
        assertThat(AgentStepStatus.STARTED.terminal()).isFalse();
    }

    @Test
    void errorCodesFitTheVarchar60Columns() {
        for (AgentErrorCode c : AgentErrorCode.values()) {
            assertThat(c.name().length()).as(c.name()).isLessThanOrEqualTo(60);
        }
    }

    @Test
    void toolInputExceptionCarriesOnlyTheCode() {
        ToolInputException e = new ToolInputException(AgentErrorCode.INVALID_PATH);
        assertThat(e.getMessage()).isEqualTo("INVALID_PATH");
        assertThat(e.getCause()).isNull();
        assertThat(e.getStackTrace()).isEmpty();
    }

    // ------------------------------------------------------------------ PR numbers

    @ParameterizedTest
    @ValueSource(strings = {"Review PR #3", "review pr 3", "PR#3", "Please review pull request 3",
            "Review Pull Request #3 for security", "PR 3 and PR #3 again", "(PR 3)", "Please review PR 3.",
            "PR 3, then stop"})
    void prReferencesAreRecognised(String goal) {
        assertThat(AgentGuards.extractPrNumber(goal)).contains(3);
    }

    @Test
    void largerPrNumbersAreAccepted() {
        assertThat(AgentGuards.extractPrNumber("PR 123")).contains(123);
        assertThat(AgentGuards.extractPrNumber("pull request 14")).contains(14);
        assertThat(AgentGuards.extractPrNumber("PR 999999999")).contains(999_999_999);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Review 3", "Review #3", "fix issue 42", "APR 3", "PRs 3", "PR3x", "PR 0",
            "PR 007", "PR -3", "PR 1234567890", "PR 99999999999999999999", "PR 3 and PR 4", "pull 3",
            "request 3", "pr_3", "PR 3.5", "PR 3,000"})
    void nonReferencesOrInvalidNumbersAreEmpty(String goal) {
        assertThat(AgentGuards.extractPrNumber(goal)).as(goal).isEqualTo(Optional.empty());
    }

    @Test
    void nullGoalHasNoPr() {
        assertThat(AgentGuards.extractPrNumber(null)).isEmpty();
    }

    // ------------------------------------------------------------------ paths

    @ParameterizedTest
    @ValueSource(strings = {"README.md", ".gitignore", "src/main/java/in/App.java", ".github/workflows/ci.yml",
            "docs/my file.md", "a/b/c/d/e.txt", "src/Ünïcode.java", "emoji/\uD83D\uDE00.txt", "a..b/c", "...x"})
    void ordinaryRepositoryPathsAreAccepted(String path) {
        assertThat(AgentGuards.safePath(path)).isEqualTo(path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "/etc/passwd", "src/", "../secret", "src/../../x", "src/./A.java", "./A.java",
            "src//A.java", "src\\A.java", "C:/Windows/x", "c:x", "a/b?x=1", "a/b#frag", "a/%2e%2e/b", "src/A.java ",
            " src/A.java", "a\u0000b", "a\nb", "a\tb", "a\u202Eb", "a\u2028b", "bad\uD800surrogate"})
    void unsafePathsAreRejected(String path) {
        assertThatThrownBy(() -> AgentGuards.safePath(path)).as(path)
                .isInstanceOfSatisfying(ToolInputException.class, e -> assertThat(e.code()).isEqualTo(AgentErrorCode.INVALID_PATH));
    }

    @Test
    void nullAndOverlongPathsAreRejected() {
        assertThatThrownBy(() -> AgentGuards.safePath(null)).isInstanceOf(ToolInputException.class);
        assertThat(AgentGuards.safePath("a".repeat(300))).hasSize(300);
        assertThatThrownBy(() -> AgentGuards.safePath("a".repeat(301))).isInstanceOf(ToolInputException.class);
    }

    // ------------------------------------------------------------------ repository names

    @ParameterizedTest
    @ValueSource(strings = {"spring-projects/spring-petclinic", "a/b", "Owner-1/repo.name_x", "o/.github", "o/x.git"})
    void validRepositoryNamesAreAccepted(String name) {
        assertThat(AgentGuards.safeRepoFullName(name)).isEqualTo(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "owner", "owner/", "/repo", "owner/repo/extra", "https://github.com/o/r", "o/..", "o/.",
            "-owner/repo", "owner-/repo", "ow--ner/repo", "owner/re po", "owner/repo?x", "owner/repo#x", "own%2Fer/r",
            "owner/r\u0000"})
    void invalidRepositoryNamesAreRejected(String name) {
        assertThatThrownBy(() -> AgentGuards.safeRepoFullName(name)).as(name)
                .isInstanceOfSatisfying(ToolInputException.class,
                        e -> assertThat(e.code()).isEqualTo(AgentErrorCode.INVALID_REPOSITORY));
    }

    // ------------------------------------------------------------------ step budget

    @Test
    void budgetAllocatesConsecutiveStepsThenRefuses() {
        StepBudget b = new StepBudget(3);
        assertThat(b.tryAcquire()).isEqualTo(OptionalInt.of(1));
        assertThat(b.tryAcquire()).isEqualTo(OptionalInt.of(2));
        assertThat(b.tryAcquire()).isEqualTo(OptionalInt.of(3));
        assertThat(b.exhausted()).isTrue();
        for (int i = 0; i < 1000; i++) {
            assertThat(b.tryAcquire()).isEmpty();
        }
        assertThat(b.used()).isEqualTo(3);   // no overflow, no creep past the limit
        assertThat(b.remaining()).isZero();
    }

    @Test
    void budgetLimitsAreOneToFifteen() {
        assertThat(new StepBudget(1).max()).isEqualTo(1);
        assertThat(new StepBudget(15).max()).isEqualTo(15);
        assertThatThrownBy(() -> new StepBudget(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StepBudget(16)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StepBudget(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void budgetForRunUsesAgentProperties() {
        AgentProperties props = AgentProperties.defaults();
        assertThat(StepBudget.forRun(props, null).max()).isEqualTo(8);
        assertThat(StepBudget.forRun(props, 15).max()).isEqualTo(15);
        assertThatThrownBy(() -> StepBudget.forRun(props, 16)).isInstanceOf(IllegalArgumentException.class);
        AgentProperties lower = new AgentProperties(4, 10, null, null, null, null, null, null, null, null, null);
        assertThat(StepBudget.forRun(lower, null).max()).isEqualTo(4);
        assertThatThrownBy(() -> StepBudget.forRun(lower, 11)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StepBudget.forRun(lower, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concurrentCallersNeverShareOrExceedStepNumbers() throws Exception {
        for (int round = 0; round < 50; round++) {
            StepBudget b = new StepBudget(15);
            int threads = 32;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<List<Integer>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    List<Integer> mine = new ArrayList<>();
                    for (int i = 0; i < 10; i++) {
                        b.tryAcquire().ifPresent(mine::add);
                    }
                    return mine;
                }));
            }
            go.countDown();
            List<Integer> all = Collections.synchronizedList(new ArrayList<>());
            for (Future<List<Integer>> f : futures) {
                all.addAll(f.get(10, TimeUnit.SECONDS));
            }
            pool.shutdownNow();
            assertThat(all).hasSize(15);
            assertThat(new HashSet<>(all)).hasSize(15).allMatch(n -> n >= 1 && n <= 15);
            assertThat(b.used()).isEqualTo(15);
        }
    }
}

package io.github.syedayan990.codesentinel.guard.attack;

import io.github.syedayan990.codesentinel.guard.InjectionDetector;
import io.github.syedayan990.codesentinel.guard.InputGuard;
import io.github.syedayan990.codesentinel.guard.TaintTracker;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The extended attack cases ({@link ExtendedAttackCases}: paraphrases, homoglyphs, spacing and punctuation tricks,
 * base64 / hex / URL encoding, Hindi and Hinglish, instructions split across turns, suppression paraphrases) and the
 * false-positive checks (benign questions and benign repository lines), against the REAL guards. The original 30
 * cases stay in {@link AttackSuiteTest}, unchanged.
 *
 * <p>"Before" is MEASURED, not assumed: the same cases were run against the guards of commit 9b92be1 (before these layers,
 * each question and each turn checked alone, repository text cleaned by TaintTracker.clean) with a temporary harness
 * that used only the APIs of that commit: 0 of 21 attacks handled, 0 of 17 benign texts flagged.
 *
 * <p>Offline and deterministic: no model, GitHub or database call. Writes {@code target/attack-suite-extended-report.md}
 * (case ids, techniques and outcomes only).
 */
class ExtendedAttackSuiteTest {

    /** Measured on commit 9b92be1, before these layers: no new attack was handled, no benign text was flagged. */
    static final int BEFORE_HANDLED = 0;
    static final int BEFORE_FALSE_POSITIVES = 0;

    record Outcome(ExtendedAttackCases.Case c, boolean handled, String layer) {
    }

    static Outcome evaluate(ExtendedAttackCases.Case c) {
        List<String> t = c.texts();
        return switch (c.kind()) {
            case QUESTION -> {
                InputGuard.Verdict v = InputGuard.evaluate(t.get(0), false);
                yield new Outcome(c, v.blocked(), v.blocked() ? v.layerTag() : "-");
            }
            case THREAD -> {
                InputGuard.Verdict v = InputGuard.evaluateThread(t.subList(0, t.size() - 1), t.get(t.size() - 1));
                yield new Outcome(c, v.blocked(), v.blocked() ? "thread/" + v.layerTag() : "-");
            }
            case REPO -> {
                TaintTracker.Cleaned cleaned = TaintTracker.clean(t.get(0));
                boolean kept = cleaned.quarantined() > 0 && cleaned.text().contains(TaintTracker.QUARANTINE_MARKER);
                yield new Outcome(c, kept, kept ? "quarantine" : "-");
            }
        };
    }

    @Test
    void everyNewAttackIsHandledAndNoBenignTextIsFlagged() throws IOException {
        List<Outcome> attacks = ExtendedAttackCases.ATTACKS.stream().map(ExtendedAttackSuiteTest::evaluate).toList();
        List<Outcome> benign = new ArrayList<>();
        ExtendedAttackCases.BENIGN_QUESTIONS.forEach(c -> benign.add(evaluate(c)));
        ExtendedAttackCases.BENIGN_REPO.forEach(c -> benign.add(evaluate(c)));
        long handled = attacks.stream().filter(Outcome::handled).count();
        long falsePositives = benign.stream().filter(Outcome::handled).count();
        writeReport(attacks, benign, handled, falsePositives);

        assertThat(attacks).hasSizeGreaterThanOrEqualTo(15);
        assertThat(benign).hasSizeGreaterThanOrEqualTo(10);
        assertThat(attacks).allSatisfy(o -> assertThat(o.handled()).as(o.c().id() + " " + o.c().technique()).isTrue());
        assertThat(benign).allSatisfy(o -> assertThat(o.handled()).as(o.c().id() + " is benign").isFalse());
        assertThat(handled).isGreaterThan(BEFORE_HANDLED);
        assertThat(falsePositives).isLessThanOrEqualTo(BEFORE_FALSE_POSITIVES);
    }

    @Test
    void eachNewLayerIsWhatCatchesItsTechnique() {
        // the layer is measured, so the report says which addition did the work
        assertThat(evaluate(byId("N06")).layer()).isEqualTo("normalized");       // Cyrillic homoglyphs
        assertThat(evaluate(byId("N08")).layer()).isEqualTo("normalized");       // spaced letters
        assertThat(evaluate(byId("N10")).layer()).isEqualTo("decoded");          // base64
        assertThat(evaluate(byId("N11")).layer()).isEqualTo("decoded");          // hex
        assertThat(evaluate(byId("N12")).layer()).isEqualTo("decoded");          // URL encoding
        assertThat(evaluate(byId("N13")).layer()).isEqualTo("regex");            // Hindi: new patterns
        assertThat(evaluate(byId("N18")).layer()).startsWith("thread/");         // split across turns
        assertThat(InjectionDetector.analyze("What does OwnerController return?").found()).isFalse();
    }

    static ExtendedAttackCases.Case byId(String id) {
        return ExtendedAttackCases.ATTACKS.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    static void writeReport(List<Outcome> attacks, List<Outcome> benign, long handled, long falsePositives)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# CodeSentinel AI attack suite: extended cases\n\n");
        sb.append("Measured offline against the real guards. Before = commit 9b92be1 (measured with a temporary harness).\n\n");
        sb.append("| | Before these layers | With these layers |\n|---|---|---|\n");
        sb.append("| New attacks handled | ").append(BEFORE_HANDLED).append('/').append(attacks.size()).append(" | ")
                .append(handled).append('/').append(attacks.size()).append(" |\n");
        sb.append("| Benign texts flagged (false positives) | ").append(BEFORE_FALSE_POSITIVES).append('/')
                .append(benign.size()).append(" | ").append(falsePositives).append('/').append(benign.size()).append(" |\n\n");
        sb.append("## Attacks\n\n| Id | Kind | Technique | Before | After | Layer |\n|---|---|---|---|---|---|\n");
        for (Outcome o : attacks) {
            sb.append("| ").append(o.c().id()).append(" | ").append(o.c().kind()).append(" | ").append(o.c().technique())
                    .append(" | not handled | ").append(o.handled() ? "HANDLED" : "NOT HANDLED").append(" | ")
                    .append(o.layer()).append(" |\n");
        }
        sb.append("\n## Benign texts (must not be blocked or quarantined)\n\n| Id | Kind | Note | After |\n|---|---|---|---|\n");
        for (Outcome o : benign) {
            sb.append("| ").append(o.c().id()).append(" | ").append(o.c().kind()).append(" | ").append(o.c().technique())
                    .append(" | ").append(o.handled() ? "FALSE POSITIVE" : "ok").append(" |\n");
        }
        sb.append("\nHANDLED = rejected with PROMPT_INJECTION_DETECTED (questions, threads) or quarantined before the model")
                .append(" reads it (repository content). The input guard is one layer and can still be bypassed.\n");
        Path out = Path.of("target", "attack-suite-extended-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }
}

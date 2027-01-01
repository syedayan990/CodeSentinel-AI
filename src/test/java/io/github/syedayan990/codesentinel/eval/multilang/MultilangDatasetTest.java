package io.github.syedayan990.codesentinel.eval.multilang;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The multi-language question set ({@code eval/multilang/questions-v1.json}) is well-formed and never presents an
 * unreviewed label as verified. Offline: no network, no database, no model call.
 */
class MultilangDatasetTest {

    static final Path DATASET = Path.of("eval/multilang/questions-v1.json");
    static final Set<String> OUTCOMES = Set.of("symbol_index", "answer", "not_found", "technology_absent");
    static final Set<String> LANGUAGES = Set.of("en", "hi-Latn");

    static Map<String, Object> root;
    static List<Map<String, Object>> questions;
    static Map<String, String> commits = new HashMap<>();

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws IOException {
        root = MiniJson.parseObject(Files.readString(DATASET, StandardCharsets.UTF_8));
        questions = (List<Map<String, Object>>) root.get("questions");
        for (Map<String, Object> r : (List<Map<String, Object>>) root.get("repositories")) {
            commits.put(MiniJson.requireStr(r, "repository"), MiniJson.requireStr(r, "commitSha"));
        }
    }

    @Test
    void everyRepositoryIsPinnedToACommit() {
        assertThat(commits).containsOnlyKeys("psf/requests", "expressjs/express", "sindresorhus/ky", "spf13/cobra");
        assertThat(commits.values()).allSatisfy(sha -> assertThat(sha).matches("[0-9a-f]{40}"));
        assertThat(MiniJson.strList(root, "outcomes")).containsExactlyInAnyOrderElementsOf(OUTCOMES);
        for (Map<String, Object> q : questions) {
            String repository = MiniJson.requireStr(q, "repository");
            assertThat(commits).as(q.get("id") + " repository").containsKey(repository);
            assertThat(MiniJson.requireStr(q, "commitSha")).as(q.get("id") + " commit")
                    .isEqualTo(commits.get(repository));
        }
    }

    @Test
    void idsAndQuestionsAreUniqueAndEveryOutcomeAndLanguageIsKnown() {
        Set<String> ids = new HashSet<>();
        Set<String> texts = new HashSet<>();
        for (Map<String, Object> q : questions) {
            String id = MiniJson.requireStr(q, "id");
            assertThat(ids.add(id)).as("duplicate id " + id).isTrue();
            assertThat(texts.add(MiniJson.requireStr(q, "question").toLowerCase())).as("duplicate question " + id)
                    .isTrue();
            assertThat(MiniJson.requireStr(q, "expectedOutcome")).as(id).isIn(OUTCOMES);
            assertThat(MiniJson.requireStr(q, "language")).as(id).isIn(LANGUAGES);
        }
        assertThat(questions).hasSize(22);
    }

    @Test
    void expectedFilesAreRelativeRepositoryPaths() {
        for (Map<String, Object> q : questions) {
            for (String path : MiniJson.strList(q, "expectedFiles")) {
                assertThat(path).as(q.get("id") + " " + path)
                        .isNotBlank().doesNotStartWith("/").doesNotContain("\\").doesNotContain("..")
                        .doesNotContain("://");
            }
        }
    }

    @Test
    void symbolLookupsNameTheirDeclarationAndOtherOutcomesNameTheirEvidence() {
        for (Map<String, Object> q : questions) {
            String id = MiniJson.requireStr(q, "id");
            String outcome = MiniJson.requireStr(q, "expectedOutcome");
            List<String> files = MiniJson.strList(q, "expectedFiles");
            switch (outcome) {
                case "symbol_index" -> {
                    assertThat(files).as(id).hasSize(1);
                    assertThat(MiniJson.requireStr(q, "expectedSymbol")).as(id).isNotBlank();
                    assertThat(MiniJson.integer(q, "expectedLine")).as(id).isPositive();
                }
                case "answer", "technology_absent" -> assertThat(files).as(id).isNotEmpty();
                default -> assertThat(files).as(id).isEmpty();
            }
        }
    }

    @Test
    void noLabelIsPresentedAsVerifiedWithoutAReviewer() {
        for (Map<String, Object> q : questions) {
            String id = MiniJson.requireStr(q, "id");
            String status = MiniJson.requireStr(q, "reviewStatus");
            assertThat(status).as(id).isIn("NEEDS_HUMAN_REVIEW", "HUMAN_VERIFIED");
            if (status.equals("HUMAN_VERIFIED")) {
                assertThat(MiniJson.requireStr(q, "reviewedBy")).as(id).isNotBlank();
            }
            if (Set.of("technology_absent", "not_found").contains(MiniJson.requireStr(q, "expectedOutcome"))) {
                assertThat(status).as(q.get("id") + " is not verified yet").isEqualTo("NEEDS_HUMAN_REVIEW");
            }
        }
        assertThat(MiniJson.requireStr(root, "labelPolicy")).contains("NEEDS_HUMAN_REVIEW");
    }
}

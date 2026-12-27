package in.CodeSentinel.CodeSentinel_AI.eval.quality;

import in.CodeSentinel.CodeSentinel_AI.eval.answer.json.MiniJson;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Milestone 1: the RAG quality dataset ({@code eval/quality/rag-quality-v2.json}) is well-formed, covers the 80-question
 * target, keeps TUNE and HOLDOUT apart, never claims unreviewed labels as verified, and every label is re-verified
 * against the pinned source in git objects (offline; no network, no database, no model call).
 *
 * <p>The source checks read blobs at {@code commitSha} through one {@code git cat-file --batch} process. They are
 * skipped (not failed) when git or the commit is unavailable, e.g. in a shallow CI checkout.
 */
class RagQualityDatasetTest {

    static final Path DATASET = Path.of("eval/quality/rag-quality-v2.json");
    static final List<String> CATEGORIES = List.of("ARCHITECTURE", "AUTHENTICATION", "DATABASE_CONFIG", "SPECIFIC_METHOD",
            "CROSS_FILE_FLOW", "DEBUGGING", "OUT_OF_REPOSITORY", "HARD_NEGATIVE");
    static final List<String> ABSENCE_SCOPE = List.of("src/main", "scripts", "pom.xml");

    static Map<String, Object> root;
    static List<Map<String, Object>> questions;
    static String commit;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws IOException {
        root = MiniJson.parseObject(Files.readString(DATASET, StandardCharsets.UTF_8));
        questions = (List<Map<String, Object>>) root.get("questions");
        commit = MiniJson.requireStr(root, "commitSha");
    }

    // ------------------------------------------------------------------ structure and coverage

    @Test
    void pinnedRepositoryAndCommit() {
        assertThat(MiniJson.requireStr(root, "sourceRepository")).matches("[\\w.-]+/[\\w.-]+");
        assertThat(commit).matches("[0-9a-f]{40}");
        for (Map<String, Object> q : questions) {
            assertThat(q.get("repository")).isEqualTo(root.get("sourceRepository"));
            assertThat(q.get("commitSha")).isEqualTo(commit);
        }
    }

    @Test
    void eightCategoriesOfTenWithSevenTuneAndThreeHoldout() {
        assertThat(questions).hasSize(80);
        Map<String, Map<String, Integer>> counts = new TreeMap<>();
        for (Map<String, Object> q : questions) {
            String category = MiniJson.requireStr(q, "category");
            assertThat(CATEGORIES).contains(category);
            counts.computeIfAbsent(category, c -> new TreeMap<>()).merge(MiniJson.requireStr(q, "split"), 1, Integer::sum);
        }
        assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(CATEGORIES);
        counts.values().forEach(c -> assertThat(c).isEqualTo(Map.of("TUNE", 7, "HOLDOUT", 3)));
    }

    @Test
    void idsAndQuestionsAreUniqueSoTuneAndHoldoutCannotOverlap() {
        Set<String> ids = new HashSet<>();
        Set<String> texts = new HashSet<>();
        for (Map<String, Object> q : questions) {
            assertThat(ids.add(MiniJson.requireStr(q, "id"))).as("duplicate id %s", q.get("id")).isTrue();
            String normalised = MiniJson.requireStr(q, "question").toLowerCase().replaceAll("\\W+", " ").trim();
            assertThat(texts.add(normalised)).as("duplicate question %s", q.get("id")).isTrue();
        }
    }

    @Test
    void noLabelIsPresentedAsVerifiedWithoutAReviewer() {
        for (Map<String, Object> q : questions) {
            String status = MiniJson.requireStr(q, "reviewStatus");
            assertThat(status).isIn("NEEDS_HUMAN_REVIEW", "HUMAN_VERIFIED");
            if ("HUMAN_VERIFIED".equals(status)) {
                assertThat(MiniJson.str(q, "reviewedBy")).as("%s reviewedBy", q.get("id")).isNotBlank();
            }
        }
        assertThat(MiniJson.requireStr(root, "labelPolicy")).contains("DRAFT").contains("NEEDS_HUMAN_REVIEW");
    }

    @Test
    @SuppressWarnings("unchecked")
    void answerableItemsHaveEvidenceAndFactsUnanswerableItemsHaveAbsenceEvidence() {
        for (Map<String, Object> q : questions) {
            String id = MiniJson.requireStr(q, "id");
            boolean answerable = Boolean.TRUE.equals(q.get("answerable"));
            boolean negativeCategory = Set.of("OUT_OF_REPOSITORY", "HARD_NEGATIVE").contains(q.get("category"));
            assertThat(answerable).as(id).isEqualTo(!negativeCategory);
            if (answerable) {
                List<Map<String, Object>> req = (List<Map<String, Object>>) q.get("requiredEvidence");
                assertThat(req).as(id + " required evidence").isNotEmpty();
                for (Map<String, Object> e : concat(req, (List<Map<String, Object>>) q.get("acceptableEvidence"))) {
                    assertThat(MiniJson.integer(e, "startLine")).isPositive();
                    assertThat(MiniJson.integer(e, "endLine")).isGreaterThanOrEqualTo(MiniJson.integer(e, "startLine"));
                    assertThat(MiniJson.requireStr(e, "anchor")).isNotBlank();
                }
                List<Map<String, Object>> facts = (List<Map<String, Object>>) q.get("expectedFacts");
                assertThat(facts).as(id + " facts").isNotEmpty();
                facts.forEach(f -> assertThat(MiniJson.strList(f, "evidenceTokens")).as(id).isNotEmpty());
            } else {
                assertThat(MiniJson.requireStr(q, "absenceReason")).isNotBlank();
                Map<String, Object> absence = MiniJson.obj(q, "absenceEvidence");
                Pattern.compile(MiniJson.requireStr(absence, "pattern"));          // must compile
                assertThat(MiniJson.strList(absence, "scope")).containsExactlyElementsOf(ABSENCE_SCOPE);
                assertThat(MiniJson.integer(absence, "expectedMatches")).isZero();
            }
        }
    }

    // ------------------------------------------------------------------ source verification at the pinned commit

    @Test
    @SuppressWarnings("unchecked")
    void everyEvidenceSpanAnchorAndFactIsVerifiedAgainstThePinnedSource() throws Exception {
        try (GitBlobs git = GitBlobs.open(commit)) {
            assumeTrue(git != null, "git or commit " + commit + " not available: source verification skipped");
            int spans = 0;
            for (Map<String, Object> q : questions) {
                if (!Boolean.TRUE.equals(q.get("answerable"))) {
                    continue;
                }
                String id = MiniJson.requireStr(q, "id");
                StringBuilder requiredText = new StringBuilder();
                List<Map<String, Object>> req = (List<Map<String, Object>>) q.get("requiredEvidence");
                for (Map<String, Object> e : concat(req, (List<Map<String, Object>>) q.get("acceptableEvidence"))) {
                    String path = MiniJson.requireStr(e, "path");
                    List<String> lines = git.lines(path);
                    assertThat(lines).as("%s: %s exists at the pinned commit", id, path).isNotNull();
                    int start = MiniJson.integer(e, "startLine");
                    int end = MiniJson.integer(e, "endLine");
                    assertThat(end).as("%s: %s range inside the file", id, path).isLessThanOrEqualTo(lines.size());
                    assertThat(lines.get(start - 1)).as("%s: anchor on the first line of %s:%d", id, path, start)
                            .contains(MiniJson.requireStr(e, "anchor"));
                    if (req.contains(e)) {
                        requiredText.append(String.join("\n", lines.subList(start - 1, end))).append('\n');
                    }
                    spans++;
                }
                for (Map<String, Object> f : (List<Map<String, Object>>) q.get("expectedFacts")) {
                    for (String token : MiniJson.strList(f, "evidenceTokens")) {
                        assertThat(requiredText).as("%s: fact token inside required evidence", id).contains(token);
                    }
                }
            }
            assertThat(spans).isGreaterThan(100);
        }
    }

    @Test
    void everyAbsenceClaimHasZeroMatchesAtThePinnedCommit() throws Exception {
        try (GitBlobs git = GitBlobs.open(commit)) {
            assumeTrue(git != null, "git or commit " + commit + " not available: absence verification skipped");
            List<String> scope = git.files(ABSENCE_SCOPE);
            assertThat(scope).hasSizeGreaterThan(100);
            for (Map<String, Object> q : questions) {
                if (Boolean.TRUE.equals(q.get("answerable"))) {
                    continue;
                }
                Pattern p = Pattern.compile(MiniJson.requireStr(MiniJson.obj(q, "absenceEvidence"), "pattern"),
                        Pattern.CASE_INSENSITIVE);
                List<String> matches = new ArrayList<>();
                for (String file : scope) {
                    List<String> lines = git.lines(file);
                    for (int i = 0; i < lines.size(); i++) {
                        if (p.matcher(lines.get(i)).find()) {
                            matches.add(file + ":" + (i + 1));
                        }
                    }
                }
                assertThat(matches).as("%s absence pattern %s", q.get("id"), p.pattern()).isEmpty();
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static <T> List<T> concat(List<T> a, List<T> b) {
        List<T> out = new ArrayList<>(a == null ? List.of() : a);
        if (b != null) {
            out.addAll(b);
        }
        return out;
    }

    /** Reads blobs at one commit through a single {@code git cat-file --batch} process. */
    static final class GitBlobs implements AutoCloseable {
        /** Repository whose object store is read (default: the working directory). */
        static final java.io.File REPO_DIR = new java.io.File(System.getProperty("quality.repoDir", "."));
        private final String commit;
        private final Process process;
        private final OutputStream in;
        private final InputStream out;
        private final Map<String, List<String>> cache = new HashMap<>();

        private GitBlobs(String commit, Process process) {
            this.commit = commit;
            this.process = process;
            this.in = process.getOutputStream();
            this.out = new BufferedInputStream(process.getInputStream());
        }

        /** Null when git is missing or the commit is not in the local object store. */
        static GitBlobs open(String commit) {
            try {
                Process check = new ProcessBuilder("git", "cat-file", "-e", commit + "^{commit}")
                        .directory(REPO_DIR).redirectErrorStream(true).start();
                check.getInputStream().readAllBytes();
                if (!check.waitFor(30, TimeUnit.SECONDS) || check.exitValue() != 0) {
                    return null;
                }
                return new GitBlobs(commit, new ProcessBuilder("git", "cat-file", "--batch").directory(REPO_DIR).start());
            } catch (IOException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        List<String> files(List<String> scope) throws IOException, InterruptedException {
            List<String> cmd = new ArrayList<>(List.of("git", "ls-tree", "-r", "--name-only", commit, "--"));
            cmd.addAll(scope);
            Process p = new ProcessBuilder(cmd).directory(REPO_DIR).start();
            String listing = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(30, TimeUnit.SECONDS);
            return listing.lines().filter(l -> !l.isBlank()).toList();
        }

        /** The file's lines at the commit (CRLF normalised), or null when the path does not exist there. */
        List<String> lines(String path) throws IOException {
            if (cache.containsKey(path)) {
                return cache.get(path);
            }
            in.write((commit + ":" + path + "\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            String header = readLine();
            List<String> result = null;
            if (!header.endsWith(" missing")) {
                int size = Integer.parseInt(header.substring(header.lastIndexOf(' ') + 1));
                byte[] body = out.readNBytes(size);
                out.read();                                              // trailing newline
                String text = new String(body, StandardCharsets.UTF_8).replace("\r\n", "\n");
                result = List.of(text.split("\n", -1));
            }
            cache.put(path, result);
            return result;
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            while ((c = out.read()) != -1 && c != '\n') {
                b.write(c);
            }
            return b.toString(StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            try {
                in.close();
            } catch (IOException ignored) {
                // process is being torn down
            }
            process.destroy();
        }
    }

    /** Category / split / status counts for the report (printed, never asserted beyond the checks above). */
    @Test
    void summary() {
        Map<String, Integer> status = new LinkedHashMap<>();
        questions.forEach(q -> status.merge(String.valueOf(q.get("reviewStatus")), 1, Integer::sum));
        System.out.println("rag-quality-v2: " + questions.size() + " questions, review status " + status);
    }
}

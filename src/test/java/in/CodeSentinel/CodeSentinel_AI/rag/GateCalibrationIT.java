package in.CodeSentinel.CodeSentinel_AI.rag;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Answer-policy fix issue 6, extended in Phase O3: calibration REPORT for {@code app.rag.max-distance} (the not-found
 * gate's vector threshold). It changes nothing: it measures, on {@code eval/answer/dataset-v1.json} plus the extra
 * NOT_FOUND questions in {@code eval/answer/gate-calibration-not-found-v1.json}, the best vector distance of each
 * question and the gate's outcome at thresholds 0.30 to 0.90 (step 0.02), and writes
 * {@code target/gate-calibration-report.md}.
 *
 * <p>Phase O3 rules: the threshold is CHOSEN ON THE TUNE SPLIT ONLY ({@link #recommended}: keep 100 % of the TUNE
 * answerable questions, refuse as many NOT_FOUND questions as possible, lowest threshold among ties); HOLDOUT is
 * reported separately and never used to choose. The first O3 run used "at least 95 % answerable recall"
 * ({@link #ALT_MIN_RECALL}); it is still reported as an alternative so the refinement stays visible.
 * Answerable questions whose expected files are no longer in the repository's indexed chunks (drift) are excluded and
 * listed, as are any ids passed with {@code -Dcalibration.exclude=ID,ID}.
 *
 * <p><b>Opt-in exactly like {@link RetrievalBenchmarkIT}</b> (disabled unless {@code -Dcodesentinel.benchmark.live=true};
 * an explicit {@code -Dbenchmark.jdbc-url}, read-only connections, never a default database). Question embeddings are
 * PAID: they are computed only with {@code -Dbenchmark.embed=true} AND {@code -Dcodesentinel.benchmark.paid-embeddings=true}
 * AND OPENAI_API_KEY, at most {@link #MAX_PAID_EMBEDDINGS} of them, once, then cached in
 * {@code target/gate-calibration/question-embeddings.json}. The repository must be named explicitly with
 * {@code -Dcalibration.repo=owner/name}.
 *
 * <p>Thresholds are judged with the PRODUCTION gate ({@link NotFoundGate#decide}, overview / identifier / literal /
 * coverage bypasses included) on the PRODUCTION retrieval ({@link HybridRetriever}, app.rag.* from application.yml).
 * Output contains question ids and numbers only.
 */
@EnabledIfSystemProperty(named = RetrievalBenchmarkIT.OPT_IN, matches = "true")
class GateCalibrationIT {

    static final Path DATASET = Path.of("eval/answer/dataset-v1.json");
    static final Path EXTRA_NOT_FOUND = Path.of("eval/answer/gate-calibration-not-found-v1.json");
    static final Path CACHE = Path.of("target/gate-calibration/question-embeddings.json");
    static final Path REPORT = Path.of("target/gate-calibration-report.md");
    static final String CACHE_FORMAT = "codesentinel-gate-calibration-embeddings-v1";
    /** Phase O3: 0.30 to 0.90 in steps of 0.02 (31 thresholds), rounded to two decimals. */
    static final double[] THRESHOLDS = thresholds(0.30, 0.90, 0.02);
    /**
     * The earlier rule, kept as a documented ALTERNATIVE only (reported, never chosen): at least 95 % of the TUNE
     * answerable questions (the first O3 run; 98 % before O3).
     */
    static final double ALT_MIN_RECALL = 0.95;
    /** Hard stop on paid calls: never embed more questions than this in one run (the two files hold 70). */
    static final int MAX_PAID_EMBEDDINGS = 100;
    static final String TUNE = "TUNE";
    static final String HOLDOUT = "HOLDOUT";

    /** One question: id, text, label, split, source file, and (answerable only) the files that must be indexed. */
    record Question(String id, String text, boolean answerable, String split, String source, List<String> expectedFiles) {

        Question(String id, String text, boolean answerable) {
            this(id, text, answerable, TUNE, "dataset-v1", List.of());
        }
    }

    /** One measured question: its best distance and whether the gate let it through at each threshold. */
    record Measured(String id, boolean answerable, Double bestDistance, Map<Double, Boolean> foundAt, String split) {

        Measured(String id, boolean answerable, Double bestDistance, Map<Double, Boolean> foundAt) {
            this(id, answerable, bestDistance, foundAt, TUNE);
        }
    }

    /**
     * Gate quality at one threshold. recall = answerable questions let through; precision = answerable among passed;
     * notFoundRecall = NOT_FOUND questions refused; notFoundPrecision = NOT_FOUND among refused (NaN when nothing is
     * refused); callsSaved = questions refused (each one skips the answer-model call).
     */
    record Row(double threshold, int answerablePassed, int answerable, int unanswerableRefused, int unanswerable,
               double recall, double precision, int answerableRefused, double notFoundPrecision, double notFoundRecall,
               int callsSaved, int questions) {
    }

    // ------------------------------------------------------------------ pure calibration math (unit-tested)

    static double[] thresholds(double from, double to, double step) {
        int n = (int) Math.round((to - from) / step) + 1;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = Math.round((from + i * step) * 100) / 100.0;
        }
        return out;
    }

    static List<Row> sweep(List<Measured> measured) {
        List<Row> rows = new ArrayList<>();
        for (double t : THRESHOLDS) {
            int ans = 0, ansPassed = 0, unans = 0, unansRefused = 0, passed = 0;
            for (Measured m : measured) {
                boolean found = Boolean.TRUE.equals(m.foundAt().get(t));
                if (found) {
                    passed++;
                }
                if (m.answerable()) {
                    ans++;
                    if (found) {
                        ansPassed++;
                    }
                } else {
                    unans++;
                    if (!found) {
                        unansRefused++;
                    }
                }
            }
            int refused = measured.size() - passed;
            rows.add(new Row(t, ansPassed, ans, unansRefused, unans, ans == 0 ? 0 : (double) ansPassed / ans,
                    passed == 0 ? 0 : (double) ansPassed / passed, ans - ansPassed,
                    refused == 0 ? Double.NaN : (double) unansRefused / refused,
                    unans == 0 ? 0 : (double) unansRefused / unans, refused, measured.size()));
        }
        return rows;
    }

    /** The sweep over one split only. */
    static List<Row> sweep(List<Measured> measured, String split) {
        return sweep(measured.stream().filter(m -> split.equals(m.split())).toList());
    }

    /**
     * Phase O3 rule (refined after the first run, user decision): the two gate errors do not cost the same. Refusing an
     * answerable question gives the user a wrong "not found"; letting a NOT_FOUND question through only costs one
     * answer-model call (the model still answers NOT_FOUND). So: among the thresholds that keep 100 % of the answerable
     * questions, the one that refuses the most NOT_FOUND questions; among ties, the lowest. Null when no threshold keeps
     * every answerable question. Pass TUNE rows only.
     */
    static Double recommended(List<Row> rows) {
        Row best = null;
        for (Row r : rows) {
            if (r.answerable() > 0 && r.answerablePassed() == r.answerable()
                    && (best == null || r.unanswerableRefused() > best.unanswerableRefused())) {
                best = r;   // rows ascend by threshold, so a tie keeps the lower threshold
            }
        }
        return best == null ? null : best.threshold();
    }

    /** The earlier rule, reported as an alternative only: the lowest threshold with recall >= {@link #ALT_MIN_RECALL}. */
    static Double alternativeAtLeast95(List<Row> rows) {
        for (Row r : rows) {
            if (r.answerable() > 0 && r.recall() >= ALT_MIN_RECALL) {
                return r.threshold();
            }
        }
        return null;
    }

    /** Nearest-rank percentiles (p in 0..100) of the known distances; null entries (no vector hit) are skipped. */
    static Map<String, Double> distribution(List<Double> distances) {
        List<Double> d = distances.stream().filter(x -> x != null).sorted().toList();
        Map<String, Double> out = new LinkedHashMap<>();
        if (d.isEmpty()) {
            return out;
        }
        for (int p : new int[]{0, 10, 25, 50, 75, 90, 100}) {
            int rank = p == 0 ? 1 : (int) Math.ceil(p / 100.0 * d.size());
            out.put(p == 0 ? "min" : p == 100 ? "max" : "p" + p, d.get(Math.max(0, rank - 1)));
        }
        return out;
    }

    /**
     * Answerable questions whose expected files are not all in the indexed file set (the repository drifted from the
     * dataset's labels). NOT_FOUND questions are never drift-excluded: they are about absence.
     */
    static List<String> drifted(List<Question> questions, Set<String> indexedFiles) {
        return questions.stream()
                .filter(q -> q.answerable() && !q.expectedFiles().isEmpty() && !indexedFiles.containsAll(q.expectedFiles()))
                .map(Question::id)
                .toList();
    }

    private static String pct(double v) {
        return Double.isNaN(v) ? "n/a" : String.format(Locale.ROOT, "%.1f %%", v * 100);
    }

    private static void table(StringBuilder sb, List<Row> rows, Double highlight) {
        sb.append("| max-distance | answerable kept | answerable recall | NOT_FOUND refused | NOT_FOUND recall "
                + "| NOT_FOUND precision | model calls saved |\n|---|---|---|---|---|---|---|\n");
        for (Row r : rows) {
            boolean mark = highlight != null && r.threshold() == highlight;
            sb.append(String.format(Locale.ROOT, "| %s%.2f%s | %d/%d | %s | %d/%d | %s | %s | %d/%d |%n",
                    mark ? "**" : "", r.threshold(), mark ? "**" : "", r.answerablePassed(), r.answerable(),
                    pct(r.recall()), r.unanswerableRefused(), r.unanswerable(), pct(r.notFoundRecall()),
                    pct(r.notFoundPrecision()), r.callsSaved(), r.questions()));
        }
    }

    /** A Mermaid line chart (GitHub renders it): TUNE answerable recall and NOT_FOUND recall per threshold. */
    static String chart(List<Row> rows) {
        String x = rows.stream().map(r -> String.format(Locale.ROOT, "%.2f", r.threshold()))
                .collect(Collectors.joining(", "));
        String recall = rows.stream().map(r -> String.format(Locale.ROOT, "%.0f", r.recall() * 100))
                .collect(Collectors.joining(", "));
        String nf = rows.stream().map(r -> String.format(Locale.ROOT, "%.0f", r.notFoundRecall() * 100))
                .collect(Collectors.joining(", "));
        return "```mermaid\nxychart-beta\n    title \"TUNE: answerable recall (rising) vs NOT_FOUND recall (falling)\"\n"
                + "    x-axis \"max-distance\" [" + x + "]\n    y-axis \"%\" 0 --> 100\n"
                + "    line [" + recall + "]\n    line [" + nf + "]\n```\n";
    }

    static String report(List<Measured> measured, List<Row> tuneRows, double current) {
        return report(measured, tuneRows, current, List.of());
    }

    static String report(List<Measured> measured, List<Row> tuneRows, double current, List<String> excluded) {
        StringBuilder sb = new StringBuilder("# Not-found gate calibration (app.rag.max-distance)\n\n");
        sb.append("- Questions measured: ").append(measured.size()).append(" (TUNE ")
                .append(measured.stream().filter(m -> TUNE.equals(m.split())).count()).append(", HOLDOUT ")
                .append(measured.stream().filter(m -> HOLDOUT.equals(m.split())).count()).append(")\n");
        sb.append("- Excluded (drift or -Dcalibration.exclude): ")
                .append(excluded.isEmpty() ? "none" : String.join(", ", excluded)).append('\n');
        sb.append("- Current value: ").append(current).append('\n');
        sb.append("- Rule: keep 100 % of the TUNE answerable questions, refuse as many NOT_FOUND questions as possible, "
                + "lowest threshold among ties; chosen on TUNE only, HOLDOUT reported separately\n\n");

        sb.append("## Best vector distance\n\n| Split | Set | n | min | p10 | p25 | p50 | p75 | p90 | max |\n"
                + "|---|---|---|---|---|---|---|---|---|---|\n");
        for (String split : List.of(TUNE, HOLDOUT)) {
            for (boolean answerable : new boolean[]{true, false}) {
                List<Double> d = measured.stream().filter(m -> split.equals(m.split()) && m.answerable() == answerable)
                        .map(Measured::bestDistance).toList();
                if (d.isEmpty()) {
                    continue;
                }
                sb.append("| ").append(split).append(" | ").append(answerable ? "answerable" : "NOT_FOUND").append(" | ")
                        .append(d.size());
                distribution(d).values().forEach(v -> sb.append(" | ").append(String.format(Locale.ROOT, "%.3f", v)));
                sb.append(" |\n");
            }
        }

        Double rec = recommended(tuneRows);
        sb.append("\n## TUNE: gate at each threshold (production rules, bypasses included)\n\n");
        table(sb, tuneRows, rec);
        sb.append("\n").append(chart(tuneRows));

        sb.append("\n## Recommendation (TUNE only)\n\n").append(rec == null
                ? "No threshold keeps 100 % of the TUNE answerable questions: keep the current value and investigate.\n"
                : String.format(Locale.ROOT, "Set app.rag.max-distance to %.2f: it keeps 100 %% of the TUNE answerable "
                        + "questions and refuses the most NOT_FOUND questions (lowest threshold among ties).%n", rec));
        Double alt = alternativeAtLeast95(tuneRows);
        sb.append(String.format(Locale.ROOT, "%nAlternative (earlier rule, not chosen): >= %.0f %% answerable recall "
                + "would give %s.%n", ALT_MIN_RECALL * 100, alt == null ? "none" : String.format(Locale.ROOT, "%.2f", alt)));
        sb.append("\nTUNE answerable questions refused at the recommended threshold (ids):");
        appendRefused(sb, measured, TUNE, rec);

        List<Row> holdout = sweep(measured, HOLDOUT);
        sb.append("\n\n## HOLDOUT (not used to choose)\n\n");
        if (rec != null) {
            holdout.stream().filter(r -> r.threshold() == rec).findFirst().ifPresent(r -> sb.append(String.format(
                    Locale.ROOT, "At %.2f: answerable recall %s (%d/%d), NOT_FOUND recall %s (%d/%d), NOT_FOUND "
                            + "precision %s, model calls saved %d/%d.%n%n", rec, pct(r.recall()), r.answerablePassed(),
                    r.answerable(), pct(r.notFoundRecall()), r.unanswerableRefused(), r.unanswerable(),
                    pct(r.notFoundPrecision()), r.callsSaved(), r.questions())));
        }
        table(sb, holdout, rec);
        sb.append("\nHOLDOUT answerable questions refused at the recommended threshold (ids):");
        appendRefused(sb, measured, HOLDOUT, rec);
        return sb.append('\n').toString();
    }

    private static void appendRefused(StringBuilder sb, List<Measured> measured, String split, Double rec) {
        boolean any = false;
        for (Measured m : measured) {
            if (split.equals(m.split()) && m.answerable() && rec != null && !Boolean.TRUE.equals(m.foundAt().get(rec))) {
                sb.append(' ').append(m.id());
                any = true;
            }
        }
        if (!any) {
            sb.append(" none");
        }
    }

    // ------------------------------------------------------------------ live measurement (opt-in, never in CI)

    /** dataset-v1 only (50 questions), with split and expected files. */
    static List<Question> dataset() throws IOException {
        return load(DATASET, "dataset-v1");
    }

    /** The Phase O3 extra NOT_FOUND questions (separate file; dataset-v1 is unchanged). */
    static List<Question> extraNotFound() throws IOException {
        return load(EXTRA_NOT_FOUND, "gate-calibration-not-found-v1");
    }

    @SuppressWarnings("unchecked")
    private static List<Question> load(Path file, String source) throws IOException {
        Map<String, Object> root = JsonMapper.builder().build().readValue(file.toFile(), Map.class);
        List<Question> out = new ArrayList<>();
        for (Map<String, Object> q : (List<Map<String, Object>>) root.get("questions")) {
            Object files = q.get("expectedFiles");
            out.add(new Question((String) q.get("id"), (String) q.get("question"),
                    Boolean.TRUE.equals(q.get("answerable")), (String) q.getOrDefault("split", TUNE), source,
                    files == null ? List.of() : List.copyOf((List<String>) files)));
        }
        return out;
    }

    @Test
    void reportTheDistanceDistributionAndTheGateAtEachThreshold() throws Exception {
        String repoName = System.getProperty("calibration.repo");
        Assumptions.assumeTrue(repoName != null && !repoName.isBlank(),
                "Name the indexed dataset repository with -Dcalibration.repo=owner/name.");
        JdbcTemplate jdbc = RetrievalBenchmarkIT.readOnlyJdbc(RetrievalBenchmarkIT.Gate.from(System::getProperty));
        List<Map<String, Object>> repo = jdbc.queryForList(
                "SELECT id, user_id FROM repos WHERE full_name = ? AND last_indexed_sha IS NOT NULL", repoName);
        Assumptions.assumeTrue(repo.size() == 1, "Repository " + repoName + " is not indexed in this database.");
        long repoId = ((Number) repo.get(0).get("id")).longValue();
        long userId = ((Number) repo.get(0).get("user_id")).longValue();

        List<Question> all = new ArrayList<>(dataset());
        all.addAll(extraNotFound());
        Set<String> indexedFiles = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT file_path FROM code_chunks WHERE repo_id = ?", String.class, repoId));
        List<String> excluded = new ArrayList<>(drifted(all, indexedFiles));
        String extra = System.getProperty("calibration.exclude", "");
        for (String id : extra.split(",")) {
            if (!id.isBlank() && !excluded.contains(id.strip())) {
                excluded.add(id.strip());
            }
        }
        List<Question> questions = all.stream().filter(q -> !excluded.contains(q.id())).toList();

        Map<String, float[]> vectors = embeddings(questions);
        RagProperties props = RetrievalBenchmarkIT.ragProperties();
        HybridRetriever retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), props);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setReadOnly(true);

        List<Measured> measured = new ArrayList<>();
        for (Question q : questions) {
            RetrievalResult rr = tx.execute(s -> retriever.retrieve(userId, repoId, q.text(), vectors.get(q.text())));
            Map<Double, Boolean> foundAt = new LinkedHashMap<>();
            for (double t : THRESHOLDS) {
                foundAt.put(t, !NotFoundGate.decide(rr, t, QueryTerms.of(q.text()),
                        () -> retriever.evidenceSource(userId, repoId), QuestionIntent.isOverview(q.text())).notFound());
            }
            measured.add(new Measured(q.id(), q.answerable(), rr.bestDistance(), foundAt, q.split()));
        }

        String report = "<!-- " + repoName + ", " + LocalDate.now() + " -->\n"
                + report(measured, sweep(measured, TUNE), props.maxDistance(), excluded);
        Files.createDirectories(REPORT.toAbsolutePath().getParent());
        Files.writeString(REPORT, report, StandardCharsets.UTF_8);
        System.out.println(report);
        assertThat(measured).hasSize(questions.size());
    }

    /** Cached question vectors; missing ones only with the separate paid authorization (never by default). */
    @SuppressWarnings("unchecked")
    private static Map<String, float[]> embeddings(List<Question> questions) throws IOException {
        JsonMapper json = JsonMapper.builder().build();
        Map<String, float[]> vectors = new LinkedHashMap<>();
        if (Files.exists(CACHE)) {
            Map<String, Object> stored = json.readValue(CACHE.toFile(), Map.class);
            if (!CACHE_FORMAT.equals(stored.get("format"))) {
                throw new IllegalStateException("Refusing to use " + CACHE.toAbsolutePath() + ": not a calibration cache.");
            }
            ((Map<String, List<Number>>) stored.get("vectors")).forEach((q, v) -> {
                float[] f = new float[v.size()];
                for (int i = 0; i < f.length; i++) {
                    f[i] = v.get(i).floatValue();
                }
                vectors.put(q, f);
            });
        }
        List<String> missing = questions.stream().map(Question::text).filter(q -> !vectors.containsKey(q)).distinct()
                .toList();
        if (missing.isEmpty()) {
            return vectors;
        }
        if (missing.size() > MAX_PAID_EMBEDDINGS) {
            throw new IllegalStateException(missing.size() + " embeddings needed; refusing more than "
                    + MAX_PAID_EMBEDDINGS + " paid calls in one run");
        }
        boolean allowed = RetrievalBenchmarkIT.Gate.from(System::getProperty).paidEmbeddingsAuthorized();
        String key = System.getenv("OPENAI_API_KEY");
        Assumptions.assumeTrue(allowed && key != null && !key.isBlank(), missing.size()
                + " question embeddings are not cached. Re-run with -Dbenchmark.embed=true, -D"
                + RetrievalBenchmarkIT.PAID_EMBEDDINGS + "=true and OPENAI_API_KEY (paid, once).");
        long chars = missing.stream().mapToLong(String::length).sum();
        System.out.printf(Locale.ROOT, "Embedding %d questions (~%d tokens, estimated $%.6f at $0.02 per 1M tokens)%n",
                missing.size(), chars / 4 + missing.size(), (chars / 4.0 + missing.size()) * 0.02 / 1_000_000);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withInitializer(ctx -> {
                    try {
                        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                                .forEach(ps -> ctx.getEnvironment().getPropertySources().addLast(ps));
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .withPropertyValues("spring.ai.openai.api-key=" + key)
                .run(ctx -> {
                    EmbeddingModel model = ctx.getBean(EmbeddingModel.class);
                    for (String q : missing) {
                        vectors.put(q, model.embed(q));
                    }
                });
        Map<String, List<Float>> out = new LinkedHashMap<>();
        vectors.forEach((q, v) -> {
            List<Float> list = new ArrayList<>(v.length);
            for (float f : v) {
                list.add(f);
            }
            out.put(q, list);
        });
        Files.createDirectories(CACHE.toAbsolutePath().getParent());
        json.writeValue(CACHE.toFile(), Map.of("format", CACHE_FORMAT, "vectors", out));
        return vectors;
    }
}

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Answer-policy fix issue 6: calibration REPORT for {@code app.rag.max-distance} (the not-found gate's vector
 * threshold, provisional 0.80). It changes nothing: it measures, on {@code eval/answer/dataset-v1.json}, the best
 * vector distance of answerable and unanswerable questions and the gate's outcome at thresholds 0.55 to 0.85, and
 * writes {@code target/gate-calibration-report.md}.
 *
 * <p><b>Opt-in exactly like {@link RetrievalBenchmarkIT}</b> (disabled unless {@code -Dcodesentinel.benchmark.live=true};
 * an explicit {@code -Dbenchmark.jdbc-url}, read-only connections, never a default database). Question embeddings are
 * PAID: they are computed only with {@code -Dbenchmark.embed=true} AND {@code -Dcodesentinel.benchmark.paid-embeddings=true}
 * AND OPENAI_API_KEY, once, then cached in {@code target/gate-calibration/question-embeddings.json}. The repository
 * must be named explicitly with {@code -Dcalibration.repo=owner/name} (the dataset's repository, re-indexed).
 *
 * <p>Thresholds are judged with the PRODUCTION gate ({@link NotFoundGate#decide}, overview / identifier / literal /
 * coverage bypasses included) on the PRODUCTION retrieval ({@link HybridRetriever}, app.rag.* from application.yml).
 * Output contains question ids and numbers only.
 */
@EnabledIfSystemProperty(named = RetrievalBenchmarkIT.OPT_IN, matches = "true")
class GateCalibrationIT {

    static final Path DATASET = Path.of("eval/answer/dataset-v1.json");
    static final Path CACHE = Path.of("target/gate-calibration/question-embeddings.json");
    static final Path REPORT = Path.of("target/gate-calibration-report.md");
    static final String CACHE_FORMAT = "codesentinel-gate-calibration-embeddings-v1";
    static final double[] THRESHOLDS = {0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85};
    static final double MIN_RECALL = 0.98;

    /** One dataset question: id, text, label. */
    record Question(String id, String text, boolean answerable) {
    }

    /** One measured question: its best distance and whether the gate let it through at each threshold. */
    record Measured(String id, boolean answerable, Double bestDistance, Map<Double, Boolean> foundAt) {
    }

    /** Gate quality at one threshold. Recall = answerable questions let through; precision = answerable among passed. */
    record Row(double threshold, int answerablePassed, int answerable, int unanswerableRefused, int unanswerable,
               double recall, double precision) {
    }

    // ------------------------------------------------------------------ pure calibration math (unit-tested)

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
            rows.add(new Row(t, ansPassed, ans, unansRefused, unans, ans == 0 ? 0 : (double) ansPassed / ans,
                    passed == 0 ? 0 : (double) ansPassed / passed));
        }
        return rows;
    }

    /**
     * The recommended threshold: the STRICTEST (lowest) one that still lets at least {@link #MIN_RECALL} of the
     * answerable questions through. Recall can only grow with the threshold, so among the thresholds that keep 98 %
     * this is the one that refuses the most unanswerable questions. Null when none reaches 98 %.
     */
    static Double recommended(List<Row> rows) {
        for (Row r : rows) {
            if (r.answerable() > 0 && r.recall() >= MIN_RECALL) {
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

    static String report(List<Measured> measured, List<Row> rows, double current) {
        StringBuilder sb = new StringBuilder("# Not-found gate calibration (app.rag.max-distance)\n\n");
        sb.append("- Dataset: ").append(DATASET).append(", ").append(measured.size()).append(" questions\n");
        sb.append("- Current value: ").append(current).append("\n\n## Best vector distance\n\n");
        sb.append("| Set | n | ").append(String.join(" | ", distribution(List.of(0.0)).keySet())).append(" |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        for (boolean answerable : new boolean[]{true, false}) {
            List<Double> d = measured.stream().filter(m -> m.answerable() == answerable).map(Measured::bestDistance)
                    .toList();
            sb.append("| ").append(answerable ? "answerable" : "unanswerable").append(" | ").append(d.size());
            distribution(d).values().forEach(v -> sb.append(" | ").append(String.format(Locale.ROOT, "%.3f", v)));
            sb.append(" |\n");
        }
        sb.append("\n## Gate at each threshold (production rules, bypasses included)\n\n");
        sb.append("| max-distance | answerable kept | recall | unanswerable refused | precision |\n|---|---|---|---|---|\n");
        for (Row r : rows) {
            sb.append(String.format(Locale.ROOT, "| %.2f | %d/%d | %.3f | %d/%d | %.3f |%n", r.threshold(),
                    r.answerablePassed(), r.answerable(), r.recall(), r.unanswerableRefused(), r.unanswerable(),
                    r.precision()));
        }
        Double rec = recommended(rows);
        sb.append("\n## Recommendation\n\n").append(rec == null
                ? "No threshold keeps 98 % of the answerable questions: keep the current value and investigate.\n"
                : String.format(Locale.ROOT, "Set app.rag.max-distance to %.2f: the strictest threshold that keeps at "
                        + "least 98 %% of the answerable questions.%n", rec));
        sb.append("\nAnswerable questions refused at the recommended threshold (ids):");
        for (Measured m : measured) {
            if (m.answerable() && rec != null && !Boolean.TRUE.equals(m.foundAt().get(rec))) {
                sb.append(' ').append(m.id());
            }
        }
        return sb.append('\n').toString();
    }

    // ------------------------------------------------------------------ live measurement (opt-in, never in CI)

    @SuppressWarnings("unchecked")
    static List<Question> dataset() throws IOException {
        Map<String, Object> root = JsonMapper.builder().build().readValue(DATASET.toFile(), Map.class);
        List<Question> out = new ArrayList<>();
        for (Map<String, Object> q : (List<Map<String, Object>>) root.get("questions")) {
            out.add(new Question((String) q.get("id"), (String) q.get("question"),
                    Boolean.TRUE.equals(q.get("answerable"))));
        }
        return out;
    }

    @Test
    void reportTheDistanceDistributionAndTheGateAtEachThreshold() throws Exception {
        String repoName = System.getProperty("calibration.repo");
        Assumptions.assumeTrue(repoName != null && !repoName.isBlank(),
                "Name the re-indexed dataset repository with -Dcalibration.repo=owner/name.");
        JdbcTemplate jdbc = RetrievalBenchmarkIT.readOnlyJdbc(RetrievalBenchmarkIT.Gate.from(System::getProperty));
        List<Map<String, Object>> repo = jdbc.queryForList(
                "SELECT id, user_id FROM repos WHERE full_name = ? AND last_indexed_sha IS NOT NULL", repoName);
        Assumptions.assumeTrue(repo.size() == 1, "Repository " + repoName + " is not indexed in this database.");
        long repoId = ((Number) repo.get(0).get("id")).longValue();
        long userId = ((Number) repo.get(0).get("user_id")).longValue();

        List<Question> questions = dataset();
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
            measured.add(new Measured(q.id(), q.answerable(), rr.bestDistance(), foundAt));
        }

        List<Row> rows = sweep(measured);
        String report = report(measured, rows, props.maxDistance());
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
        List<String> missing = questions.stream().map(Question::text).filter(q -> !vectors.containsKey(q)).toList();
        if (missing.isEmpty()) {
            return vectors;
        }
        boolean allowed = RetrievalBenchmarkIT.Gate.from(System::getProperty).paidEmbeddingsAuthorized();
        String key = System.getenv("OPENAI_API_KEY");
        Assumptions.assumeTrue(allowed && key != null && !key.isBlank(), missing.size()
                + " question embeddings are not cached. Re-run with -Dbenchmark.embed=true, -D"
                + RetrievalBenchmarkIT.PAID_EMBEDDINGS + "=true and OPENAI_API_KEY (paid, once).");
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

package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.eval.answer.EvalRunner;
import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.metrics.AnswerMetrics;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.eval.answer.report.ReportBuilder;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.api.ChatAnswer;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import io.github.syedayan990.codesentinel.rag.trace.CandidateRef;
import io.github.syedayan990.codesentinel.rag.trace.PromptBounds;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.PreCallListener;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OPT-IN live answer-quality and performance evaluation. Disabled unless
 * {@code -Dcodesentinel.eval.live=true}; the {@code *IT} suffix also keeps it out of default
 * Surefire runs. A live run makes PAID OpenAI calls: only start it with explicit approval.
 *
 * <pre>
 * # isolation proof (no paid call; uses the read-only DB path when DB_USERNAME/DB_PASSWORD are set)
 * .\mvnw.cmd -o test "-Dtest=AnswerQualityEvalIT#contextIsIsolated" "-Dcodesentinel.eval.live=true" "-Dsurefire.failIfNoSpecifiedTests=false"
 *
 * # pilot (paid): 3 questions x 1
 * .\mvnw.cmd -o test "-Dtest=AnswerQualityEvalIT#runEvaluation" "-Dcodesentinel.eval.live=true" "-Dsurefire.failIfNoSpecifiedTests=false" `
 *   "-Deval.runId=pilot-01" "-Deval.userId=ID" "-Deval.repoId=ID" "-Deval.repoFullName=OWNER/NAME" `
 *   "-Deval.pricing=eval/pricing/openai-2026-12-20.json" "-Deval.limit=3" "-Deval.repetitions=1" `
 *   "-Deval.maxLogicalCalls=10" "-Deval.maxEstimatedUsd=SMALL_CAP"
 * </pre>
 * Optional: {@code -Deval.mode=STREAM} (default subset: first 10 answerable questions x 1),
 * {@code -Deval.questionIds=L01,L02}, {@code -Deval.maxAttemptsPerUnit=2}, {@code -Deval.pauseMs=1000}.
 * Environment: OPENAI_API_KEY, DB_USERNAME, DB_PASSWORD.
 *
 * <p>Isolation, budget, checkpoint and report rules: see {@link EvalContext}, BudgetGuard,
 * CheckpointStore, ReportBuilder. Same command and runId resume an interrupted run. Outputs go
 * to {@code %LOCALAPPDATA%\CodeSentinel\eval-runs\<runId>-<mode>} (never the repository or
 * OneDrive); no answer text is written anywhere.
 */
@EnabledIfSystemProperty(named = "codesentinel.eval.live", matches = "true")
class AnswerQualityEvalIT {

    private static final Duration STREAM_GRACE = Duration.ofSeconds(10);

    /** Bytes the prompt template adds around context and question (see PromptBuilder.build); generous. */
    private static final long TEMPLATE_BYTES = 128;

    /** PromptBuilder escapes XML: one input char becomes at most 6 ASCII bytes ("&apos;"). */
    private static final long ESCAPE_FACTOR = 6;

    /** Context budget counts UTF-16 chars; one char is at most 3 UTF-8 bytes (a surrogate pair is 4 for 2). */
    private static final long CONTEXT_BYTES_PER_CHAR = 3;

    private static final List<String> FINGERPRINT_SOURCES = List.of(
            "src/main/java/io/github/syedayan990/codesentinel/rag/RagService.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/RagStreamService.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/StreamingTextGate.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/PromptBuilder.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/CitationExtractor.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/GroundingVerifier.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/HybridRetriever.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/KeywordQueryBuilder.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/NotFoundGate.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/QueryTerms.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/QuestionIdentifiers.java",
            "src/main/java/io/github/syedayan990/codesentinel/rag/trace/PromptBounds.java",
            "src/test/java/io/github/syedayan990/codesentinel/rag/AnswerQualityEvalIT.java",
            "src/test/java/io/github/syedayan990/codesentinel/rag/EvalSink.java",
            "src/test/java/io/github/syedayan990/codesentinel/rag/EvalHttpAttemptGuard.java");

    // ------------------------------------------------------------------ isolation

    @Test
    void contextIsIsolated() {
        EvalHttpAttemptGuard guard = new EvalHttpAttemptGuard();
        EvalContext.runner(guard, "placeholder-not-a-real-key").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(io.github.syedayan990.codesentinel.indexing.IndexingWorker.class);
            assertThat(ctx).doesNotHaveBean(io.github.syedayan990.codesentinel.indexing.IndexingQueue.class);
            assertThat(ctx).doesNotHaveBean(io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter.class);
            assertThat(ctx).doesNotHaveBean(org.springframework.data.redis.connection.RedisConnectionFactory.class);
            assertThat(ctx).doesNotHaveBean(org.flywaydb.core.Flyway.class);
            assertThat(ctx).doesNotHaveBean(jakarta.persistence.EntityManagerFactory.class);
            assertThat(ctx).doesNotHaveBean(javax.sql.DataSource.class);
            assertThat(EvalContext.prove(ctx, guard).maxHttpAttemptsPerLogicalCall()).isPresent();
        });
        String user = System.getenv("DB_USERNAME");
        String password = System.getenv("DB_PASSWORD");
        if (user != null && password != null) {
            JdbcTemplate jdbc = EvalContext.readOnlyJdbc(dbUrl(), user, password);
            assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
            // A write attempt must be refused by PostgreSQL itself (nothing is created).
            assertThatThrownBy(() -> jdbc.execute("CREATE TEMP TABLE eval_write_probe(x int)"))
                    .hasMessageContaining("read-only");
        }
    }

    // ------------------------------------------------------------------ live run

    @Test
    void runEvaluation() throws Exception {
        Settings s = Settings.fromSystem();
        String apiKey = requireEnv("OPENAI_API_KEY");
        String dbUser = requireEnv("DB_USERNAME");
        String dbPassword = requireEnv("DB_PASSWORD");

        AnswerDataset dataset = AnswerDataset.parse(Files.readAllBytes(s.dataset));
        PricingSnapshot pricing = PricingSnapshot.parse(Files.readAllBytes(s.pricing));
        GitState git = GitState.read(Path.of("").toAbsolutePath());

        EvalHttpAttemptGuard guard = new EvalHttpAttemptGuard();
        Exception[] failure = new Exception[1];
        EvalContext.runner(guard, apiKey).run(ctx -> {
            try {
                runInContext(s, dataset, pricing, git, guard,
                        ctx.getBean(OpenAiChatModel.class), ctx.getBean(OpenAiEmbeddingModel.class),
                        EvalContext.prove(ctx, guard), EvalContext.readOnlyJdbc(dbUrl(), dbUser, dbPassword));
            } catch (Exception e) {
                failure[0] = e;
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
    }

    private static void runInContext(Settings s, AnswerDataset dataset, PricingSnapshot pricing, GitState git,
                                     EvalHttpAttemptGuard guard, OpenAiChatModel chatModel,
                                     OpenAiEmbeddingModel embeddingModel, EvalContext.ClientProof proof,
                                     JdbcTemplate jdbc) throws Exception {
        // ---- provider bounds: refuse before any paid request when they cannot be proven
        int maxAttempts = proof.maxHttpAttemptsPerLogicalCall().orElseThrow(() -> new IllegalStateException(
                "HTTP attempt bound UNKNOWN (guard missing, per-request override or differing retries). Live run refused."));
        if (proof.maxCompletionTokens() == null || proof.maxCompletionTokens() < 1) {
            throw new IllegalStateException("max-completion-tokens is not enforced; output cost is unbounded. Refused.");
        }
        if (!"on".equals(jdbc.queryForObject("SHOW transaction_read_only", String.class))) {
            throw new IllegalStateException("Database path is not read-only. Refused.");
        }

        // ---- actual indexed repository identity (read-only), then the REAL ownership check
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT user_id, full_name, last_indexed_sha FROM repos WHERE id = ?", s.repoId);
        String actualName = (String) row.get("full_name");
        String actualSha = (String) row.get("last_indexed_sha");
        RagProperties ragProps = EvalContext.ragProperties();
        PermissionFilter permissionFilter = new PermissionFilter(EvalContext.readOnlyRepos(jdbc));
        Repo owned = permissionFilter.requireIndexedRepo(s.userId, s.repoId);
        Set<String> indexedPaths = new TreeSet<>(jdbc.queryForList(
                "SELECT DISTINCT c.file_path FROM code_chunks c JOIN repos r ON r.id = c.repo_id"
                        + " WHERE c.repo_id = ? AND r.user_id = ?", String.class, owned.getId(), s.userId));
        List<String> errors = dataset.validateForRun(indexedPaths, s.repoFullName, actualName, actualSha);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Dataset/repository validation failed; live run refused: " + errors);
        }

        // ---- planned questions and static per-call bounds
        List<String> planned = s.plannedQuestionIds(dataset);
        long maxQuestionBytes = 0;
        for (AnswerDataset.Question q : dataset.questions()) {
            if (planned.contains(q.id())) {
                maxQuestionBytes = Math.max(maxQuestionBytes, PromptBounds.utf8Bytes(q.question()));
            }
        }
        long maxChatInput = PromptBounds.utf8Bytes(PromptBuilder.SYSTEM_PROMPT)
                + CONTEXT_BYTES_PER_CHAR * ragProps.maxContextChars() + TEMPLATE_BYTES
                + ESCAPE_FACTOR * maxQuestionBytes + PromptBounds.CHAT_FRAMING_TOKENS;
        long maxEmbeddingInput = maxQuestionBytes + PromptBounds.EMBEDDING_FRAMING_TOKENS;

        // ---- manifest (every cost / reproducibility setting pinned)
        RagStreamProperties streamProps = EvalContext.streamProperties();
        Map<String, String> settings = new TreeMap<>(proof.settings());
        settings.put("rag", ragProps.toString());
        settings.put("stream", streamProps.toString());
        settings.put("baseUrl", String.valueOf(Binder.get(EvalContext.ymlEnvironment())
                .bind("spring.ai.openai.base-url", String.class).orElse("default")));
        settings.put("sourcesSha256", sourcesSha256());
        settings.put("datasetPath", s.dataset.toString().replace('\\', '/'));
        settings.put("pauseMs", String.valueOf(s.pauseMs));
        RunManifest manifest = new RunManifest(RunManifest.SCHEMA_VERSION, s.runId, dataset.version(), dataset.sha256(),
                dataset.questions().size(), actualName, actualSha, git.head, git.dirty, git.dirtyDiffSha256,
                proof.chatModel(), proof.embeddingModel(), pricing.snapshotId(), pricing.contentSha256(),
                s.maxLogicalCalls, s.maxEstimatedUsd, maxAttempts, maxChatInput, proof.maxCompletionTokens(),
                maxEmbeddingInput, s.mode, s.repetitions, s.maxAttemptsPerUnit, planned, settings);

        BudgetGuard budget = new BudgetGuard(
                new BudgetGuard.Limits(manifest.maxLogicalCalls(), new BigDecimal(manifest.maxEstimatedUsd())),
                new BudgetGuard.CallBounds(manifest.chatModel(), maxChatInput, proof.maxCompletionTokens(),
                        manifest.embeddingModel(), maxEmbeddingInput, maxAttempts), pricing);

        // ---- the real production RAG components, built by hand
        HybridRetriever retriever = EvalContext.transactionalRetriever(jdbc, ragProps);
        CitationExtractor citations = new CitationExtractor();
        RagService rag = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(ragProps),
                citations, new GroundingVerifier(new CitationExtractor()), ragProps, ChatClient.builder(chatModel));
        RagStreamService streams = "STREAM".equals(s.mode) ? new RagStreamService(rag, citations, streamProps) : null;

        Path runDir = runDir(s.runId, s.mode);
        try (CheckpointStore store = CheckpointStore.open(runDir, manifest)) {
            EvalRunner.UnitExecutor executor = (key, q, veto) -> streams == null
                    ? blocking(rag, guard, s, key, q, veto)
                    : streaming(rag, streams, streamProps, guard, s, key, q, veto);
            EvalRunner.SessionResult session = EvalRunner.run(store, dataset, budget, executor, s.pauseMs);

            Map<String, Object> env = new TreeMap<>();
            env.put("javaVersion", System.getProperty("java.version"));
            env.put("os", System.getProperty("os.name"));
            env.put("springAi", "2.1.0");
            env.put("openaiJava", "4.101.0");
            env.put("lastSessionStop", session.stopReason());
            env.put("sinkNote", "streaming sink delivery is in-process, not browser/network delivery");
            ReportBuilder.Report report = ReportBuilder.build(manifest, dataset, pricing, store.events(),
                    budget.summary(), env);
            writeAtomically(runDir.resolve("report.json"), MiniJson.write(report.json()));
            writeAtomically(runDir.resolve("report.md"), report.markdown());
        } finally {
            if (streams != null) {
                streams.destroy();
            }
        }
    }

    // ------------------------------------------------------------------ unit execution

    private static RunResult blocking(RagService rag, EvalHttpAttemptGuard guard, Settings s, EvalKey key,
                                      AnswerDataset.Question q, PreCallListener veto) {
        int chat0 = guard.attempts(CallKind.CHAT);
        int emb0 = guard.attempts(CallKind.EMBEDDING);
        RecordingRagTrace trace = new RecordingRagTrace(veto);
        ChatAnswer answer = null;
        String failure = null;
        try {
            answer = rag.ask(s.userId, s.repoId, q.question(), trace);
        } catch (BudgetGuard.BudgetRefusedException e) {
            failure = "BUDGET_REFUSED";
        } catch (ApiException e) {
            failure = e.getCode();
        } catch (RuntimeException e) {
            failure = "ERROR_" + e.getClass().getSimpleName();
        }
        trace.finish();
        TraceSnapshot t = trace.snapshot();
        List<String> cited = answer == null ? List.of()
                : answer.citations().stream().map(Citation::filePath).distinct().toList();
        List<String> refs = answer == null ? List.of()
                : answer.citations().stream().map(c -> c.filePath() + ":" + c.startLine() + "-" + c.endLine()).toList();
        Boolean mentions = answer == null ? null : AnswerMetrics.mentionsAll(answer.answer(), q.mustMention());
        // The answer text is not kept beyond this point.
        String outcome = failure != null ? failedOutcome(t) : t.outcome() == null ? "COMPLETED" : t.outcome().name();
        return result(key, outcome, failure != null ? failure : t.failureCode(),
                answer == null ? null : answer.found(), answer == null ? null : answer.grounded(),
                answer == null ? null : answer.llmCalled(), cited, refs, mentions, t,
                guard.attempts(CallKind.CHAT) - chat0, guard.attempts(CallKind.EMBEDDING) - emb0);
    }

    private static RunResult streaming(RagService rag, RagStreamService streams, RagStreamProperties props,
                                       EvalHttpAttemptGuard guard, Settings s, EvalKey key,
                                       AnswerDataset.Question q, PreCallListener veto) throws InterruptedException {
        int chat0 = guard.attempts(CallKind.CHAT);
        int emb0 = guard.attempts(CallKind.EMBEDDING);
        RecordingRagTrace trace = new RecordingRagTrace(veto);
        EvalSink sink = new EvalSink(trace, q.mustMention());
        String failure = null;
        try {
            RagService.Prepared prepared = rag.prepare(s.userId, s.repoId, q.question(), trace);
            RagStreamService.Handle handle = streams.start(prepared, sink);
            if (!sink.await(props.maxDuration().plus(STREAM_GRACE))) {
                handle.cancel();
                failure = "EVAL_SINK_TIMEOUT";
            }
        } catch (BudgetGuard.BudgetRefusedException e) {
            failure = "BUDGET_REFUSED";
        } catch (ApiException e) {
            failure = e.getCode();
        } catch (RuntimeException e) {
            failure = "ERROR_" + e.getClass().getSimpleName();
        }
        trace.finish();
        TraceSnapshot t = trace.snapshot();
        EvalSink.Terminal term = sink.terminal();
        boolean done = term != null && term.done();
        String outcome = failure != null ? failedOutcome(t)
                : t.outcome() == null ? "FAILED" : t.outcome().name();
        if (!done && ("COMPLETED".equals(outcome))) {
            outcome = "FAILED";   // completed upstream but the terminal never reached the sink
        }
        return result(key, outcome, failure != null ? failure : t.failureCode(),
                done ? term.found() : null, done ? term.grounded() : null,
                t.chatLogicalCalls() > 0, done ? term.citedPaths() : List.of(),
                done ? term.citationRefs() : List.of(), done ? term.mentionsAll() : null, t,
                guard.attempts(CallKind.CHAT) - chat0, guard.attempts(CallKind.EMBEDDING) - emb0);
    }

    private static String failedOutcome(TraceSnapshot t) {
        Outcome o = t.outcome();
        return o == Outcome.TIMEOUT || o == Outcome.CANCELLED ? o.name() : "FAILED";
    }

    private static RunResult result(EvalKey key, String outcome, String failureCode, Boolean found, Boolean grounded,
                                    Boolean llmCalled, List<String> cited, List<String> refs, Boolean mentionsAll,
                                    TraceSnapshot t, int chatAttempts, int embeddingAttempts) {
        Map<String, Long> stages = new TreeMap<>();
        t.stageMs().forEach((k, v) -> stages.put(k.name(), v));
        return new RunResult(key.questionId(), key.repetition(), key.mode(), key.attempt(),
                outcome, "COMPLETED".equals(outcome) || "NOT_CALLED".equals(outcome) ? null : failureCode,
                found, grounded, t.grounding(), llmCalled, t.gateReason(),
                t.rankedCandidates().stream().map(CandidateRef::path).toList(),
                t.sentExcerpts().stream().map(CandidateRef::path).toList(),
                cited, refs, mentionsAll, stages, t.totalMs(),
                t.streamMarkMs().get(StreamMark.PROVIDER_FIRST_CHUNK), t.streamMarkMs().get(StreamMark.PROVIDER_FIRST_TEXT),
                t.streamMarkMs().get(StreamMark.SINK_FIRST_TOKEN), t.streamMarkMs().get(StreamMark.STREAM_DONE),
                t.chatUsage(), t.embeddingUsage(), t.responseModel(), t.embeddingModel(),
                t.chatLogicalCalls(), t.embeddingLogicalCalls(), t.chatInputTokenBound(), t.embeddingInputTokenBound(),
                t.chatLogicalCalls() == 0 ? null : chatAttempts,
                t.embeddingLogicalCalls() == 0 ? null : embeddingAttempts,
                t.accountingAnomalies());
    }

    // ------------------------------------------------------------------ settings and helpers

    private record Settings(String runId, long userId, long repoId, String repoFullName, Path dataset, Path pricing,
                            String mode, int repetitions, int maxAttemptsPerUnit, int maxLogicalCalls,
                            String maxEstimatedUsd, Integer limit, List<String> questionIds, long pauseMs) {

        static Settings fromSystem() {
            List<String> missing = new ArrayList<>();
            for (String k : List.of("eval.runId", "eval.userId", "eval.repoId", "eval.repoFullName", "eval.pricing",
                    "eval.maxLogicalCalls", "eval.maxEstimatedUsd")) {
                if (System.getProperty(k) == null || System.getProperty(k).isBlank()) {
                    missing.add(k);
                }
            }
            if (!missing.isEmpty()) {
                throw new IllegalStateException("Missing required -D settings (nothing is defaulted or guessed): " + missing);
            }
            String mode = System.getProperty("eval.mode", "BLOCKING");
            String ids = System.getProperty("eval.questionIds");
            String limit = System.getProperty("eval.limit");
            return new Settings(System.getProperty("eval.runId"),
                    Long.parseLong(System.getProperty("eval.userId")), Long.parseLong(System.getProperty("eval.repoId")),
                    System.getProperty("eval.repoFullName"),
                    Path.of(System.getProperty("eval.dataset", "eval/answer/dataset-v1.json")),
                    Path.of(System.getProperty("eval.pricing")), mode,
                    Integer.parseInt(System.getProperty("eval.repetitions", "STREAM".equals(mode) ? "1" : "3")),
                    Integer.parseInt(System.getProperty("eval.maxAttemptsPerUnit", "2")),
                    Integer.parseInt(System.getProperty("eval.maxLogicalCalls")),
                    System.getProperty("eval.maxEstimatedUsd"),
                    limit == null ? null : Integer.parseInt(limit),
                    ids == null ? null : List.of(ids.split(",")),
                    Long.parseLong(System.getProperty("eval.pauseMs", "1000")));
        }

        List<String> plannedQuestionIds(AnswerDataset d) {
            List<String> all;
            if (questionIds != null) {
                all = questionIds.stream().map(String::trim).toList();
                for (String id : all) {
                    if (d.questions().stream().noneMatch(q -> q.id().equals(id))) {
                        throw new IllegalArgumentException("Unknown question id " + id);
                    }
                }
            } else if ("STREAM".equals(mode)) {
                all = d.questions().stream().filter(AnswerDataset.Question::answerable).limit(10)
                        .map(AnswerDataset.Question::id).toList();
            } else {
                all = d.questions().stream().map(AnswerDataset.Question::id).toList();
            }
            return limit == null ? all : all.subList(0, Math.min(limit, all.size()));
        }
    }

    /** Git identity of the working tree, read-only (rev-parse / status / diff); untracked files are hashed too. */
    private record GitState(String head, boolean dirty, String dirtyDiffSha256) {

        static GitState read(Path root) throws Exception {
            String head = git(root, "rev-parse", "HEAD").trim();
            String status = git(root, "status", "--porcelain=v1", "-uall");
            if (status.isBlank()) {
                return new GitState(head, false, null);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(status.getBytes(StandardCharsets.UTF_8));
            md.update(git(root, "diff", "--binary", "HEAD").getBytes(StandardCharsets.UTF_8));
            for (String path : git(root, "ls-files", "--others", "--exclude-standard").split("\n")) {
                if (!path.isBlank()) {
                    md.update(path.getBytes(StandardCharsets.UTF_8));
                    md.update(Files.readAllBytes(root.resolve(path)));
                }
            }
            return new GitState(head, true, HexFormat.of().formatHex(md.digest()));
        }

        private static String git(Path root, String... args) throws Exception {
            List<String> cmd = new ArrayList<>(List.of("git", "-C", root.toString()));
            cmd.addAll(List.of(args));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) {
                throw new IllegalStateException("git " + args[0] + " failed");
            }
            return out;
        }
    }

    private static String requireEnv(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException(name + " is not set; live run refused.");
        }
        return v;
    }

    private static String dbUrl() {
        return Binder.get(EvalContext.ymlEnvironment()).bind("spring.datasource.url", String.class).get();
    }

    private static String sourcesSha256() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (String f : FINGERPRINT_SOURCES) {
            md.update(f.getBytes(StandardCharsets.UTF_8));
            md.update(Files.readString(Path.of(f)).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** %LOCALAPPDATA%\CodeSentinel\eval-runs\<runId>-<mode>; refused if inside the repository or OneDrive. */
    static Path runDir(String runId, String mode) {
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank()) {
            throw new IllegalStateException("LOCALAPPDATA is not set");
        }
        Path dir = Path.of(local, "CodeSentinel", "eval-runs", runId + "-" + mode.toLowerCase()).toAbsolutePath().normalize();
        Path repo = Path.of("").toAbsolutePath().normalize();
        if (dir.startsWith(repo)) {
            throw new IllegalStateException("Run directory is inside the repository");
        }
        for (String od : new String[]{System.getenv("OneDrive"), System.getenv("OneDriveConsumer"),
                System.getenv("OneDriveCommercial")}) {
            if (od != null && !od.isBlank() && dir.startsWith(Path.of(od).toAbsolutePath().normalize())) {
                throw new IllegalStateException("Run directory is inside OneDrive");
            }
        }
        return dir;
    }

    private static void writeAtomically(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

}

package in.CodeSentinel.CodeSentinel_AI.rag.trace;

import in.CodeSentinel.CodeSentinel_AI.rag.trace.RecordingRagTrace.TraceSnapshot;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Endpoint;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Milestone 1: switching development tracing on and off safely, one-shot emission and bounded lists. */
class RagTraceFactoryTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(RagTraceFactory.class);

    @Test
    void offByDefaultInTheSpringContext() {
        context.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            RagTraceFactory f = ctx.getBean(RagTraceFactory.class);
            assertThat(f.enabled()).isFalse();
            assertThat(f.start(Endpoint.CHAT)).isSameAs(RagTrace.NOOP);
        });
    }

    @Test
    void enabledOnlyByTheExplicitProperty() {
        context.withPropertyValues("app.rag.trace.enabled=true").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            RagTrace t = ctx.getBean(RagTraceFactory.class).start(Endpoint.CHAT);
            assertThat(t).isInstanceOf(RecordingRagTrace.class);
            assertThat(t.traceId()).isNotBlank();
        });
        context.withPropertyValues("app.rag.trace.enabled=false").run(ctx ->
                assertThat(ctx.getBean(RagTraceFactory.class).enabled()).isFalse());
    }

    @Test
    void theEnvironmentVariableIsWiredInApplicationYamlWithAFalseDefault() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertThat(yml).contains("enabled: ${APP_RAG_TRACE_ENABLED:false}");
    }

    @Test
    void aProductionProfileRefusesEnabledTracingAtStartup() {
        for (String profile : List.of("prod", "production", "PROD")) {
            context.withPropertyValues("app.rag.trace.enabled=true", "spring.profiles.active=" + profile)
                    .run(ctx -> {
                        assertThat(ctx).hasFailed();
                        assertThat(ctx.getStartupFailure()).rootCause()
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("app.rag.trace.enabled=true is not allowed");
                    });
        }
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev", "prod");
        assertThatThrownBy(() -> new RagTraceFactory(true, env)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aProductionProfileWithTracingOffStartsNormally() {
        context.withPropertyValues("spring.profiles.active=prod").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(RagTraceFactory.class).start(Endpoint.CHAT)).isSameAs(RagTrace.NOOP);
        });
    }

    @Test
    void everyStartIsANewIndependentTrace() {
        RagTraceFactory f = RagTraceFactory.recordingTo(s -> { });
        RagTrace a = f.start(Endpoint.CHAT);
        RagTrace b = f.start(Endpoint.CHAT);
        assertThat(a).isNotSameAs(b);
        assertThat(a.traceId()).isNotEqualTo(b.traceId());
        a.gateReason("VECTOR");
        assertThat(((RecordingRagTrace) b).snapshot().gateReason()).isNull();
    }

    @Test
    void completionIsEmittedAtMostOnceEvenFromManyThreads() throws Exception {
        AtomicInteger emits = new AtomicInteger();
        RagTrace t = RagTraceFactory.recordingTo(s -> emits.incrementAndGet()).start(Endpoint.CHAT_STREAM);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread th = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                t.complete();
            });
            threads.add(th);
            th.start();
        }
        go.countDown();
        for (Thread th : threads) {
            th.join(5_000);
        }
        t.complete();
        assertThat(emits).hasValue(1);
    }

    @Test
    void aFailingSinkNeverBreaksTheRequest() {
        RagTrace t = RagTraceFactory.recordingTo(s -> {
            throw new IllegalStateException("sink down");
        }).start(Endpoint.CHAT);
        t.complete();                       // must not throw
        t.complete();
    }

    @Test
    void finishAloneDoesNotEmitOnlyCompleteDoes() {
        List<TraceSnapshot> out = new CopyOnWriteArrayList<>();
        RagTrace t = RagTraceFactory.recordingTo(out::add).start(Endpoint.CHAT_STREAM);
        t.finish();                         // RagService finishes when the model is done, before delivery
        assertThat(out).isEmpty();
        t.streamMark(TraceTypes.StreamMark.STREAM_DONE);
        t.complete();                       // the stream closes
        assertThat(out).singleElement().satisfies(s ->
                assertThat(s.streamMarkMs()).containsKey(TraceTypes.StreamMark.STREAM_DONE));
    }

    @Test
    void everyListIsBounded() {
        List<CandidateRef> many = new ArrayList<>();
        for (int i = 1; i <= 500; i++) {
            many.add(new CandidateRef("src/F" + i + ".java", 1, 2, "S" + i, i, 0.5));
        }
        RecordingRagTrace t = new RecordingRagTrace();
        t.channelCandidates(TraceTypes.Channel.VECTOR, many);
        t.channelCandidates(TraceTypes.Channel.KEYWORD, many);
        t.channelCandidates(TraceTypes.Channel.IDENTIFIER, many);
        t.rankedCandidates(many);
        t.sentExcerpts(many);
        TraceSnapshot s = t.snapshot();
        for (List<CandidateRef> l : List.of(s.vectorCandidates(), s.keywordCandidates(), s.identifierCandidates(),
                s.rankedCandidates(), s.sentExcerpts())) {
            assertThat(l).hasSize(RecordingRagTrace.MAX_LIST_SIZE);
            assertThat(l.get(0).rank()).isEqualTo(1);
        }
        t.channelCandidates(TraceTypes.Channel.VECTOR, null);
        assertThat(t.snapshot().vectorCandidates()).isEmpty();
    }

    @Test
    void theEventKeepsEachScoreUnderItsOwnName() {
        RecordingRagTrace t = new RecordingRagTrace(System::nanoTime, null, "trace-1", Endpoint.CHAT, null);
        t.channelCandidates(TraceTypes.Channel.VECTOR, List.of(new CandidateRef("a/A.java", 1, 9, "A", 1, 0.31)));
        t.channelCandidates(TraceTypes.Channel.KEYWORD, List.of(new CandidateRef("b/B.java", 1, 9, "B", 1, 0.7)));
        t.channelCandidates(TraceTypes.Channel.IDENTIFIER, List.of(new CandidateRef("c/C.java", 1, 9, "C", 1, 2.0)));
        t.rankedCandidates(List.of(new CandidateRef("a/A.java", 1, 9, "A", 1, 0.0328)));
        t.sentExcerpts(List.of(new CandidateRef("a/A.java", 1, 9, "A", 1, null)));
        t.retrievalCounts(1, 1, 1, Double.NaN);       // non-finite numbers become null, never break the event
        t.finish();

        String json = RagTraceLog.format(t.snapshot());
        Map<String, Object> root = in.CodeSentinel.CodeSentinel_AI.eval.answer.json.MiniJson.parseObject(json);
        assertThat(root.get("event")).isEqualTo("rag_trace");
        assertThat(root.get("traceId")).isEqualTo("trace-1");
        assertThat(json).contains("\"distance\":0.31", "\"tsRankCd\":0.7", "\"matchRank\":2", "\"rrf\":0.0328",
                "\"bestVectorDistance\":null");
        assertThat(json).doesNotContain("\"distance\":0.7").doesNotContain("\"rrf\":0.31");
        // sent excerpts carry no score at all
        assertThat(json).containsPattern("\"sent\":\\[\\{\"rank\":1,\"path\":\"a/A.java\",\"symbol\":\"A\",\"startLine\":1,\"endLine\":9}]");
    }
}

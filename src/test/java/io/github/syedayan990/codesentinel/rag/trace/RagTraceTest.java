package io.github.syedayan990.codesentinel.rag.trace;

import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagTraceTest {

    @Test
    void noopIsAStatelessImmutableSingletonAndDisabled() {
        assertSame(RagTrace.NOOP, RagTrace.NoopRagTrace.INSTANCE);
        assertFalse(RagTrace.NOOP.enabled());
        for (Field f : RagTrace.NoopRagTrace.class.getDeclaredFields()) {
            // Only the enum constant itself and the synthetic values array: no state.
            assertTrue(Modifier.isStatic(f.getModifiers()), "unexpected instance field " + f.getName());
        }
        // Every hook is a no-op, including the pre-call hook (never vetoes).
        RagTrace.NOOP.providerCallStarting(CallKind.CHAT, 1);
        RagTrace.NOOP.chatUsage(UsageRecord.chat(1, 1, 0, 0));
        RagTrace.NOOP.finish();
    }

    @Test
    void stagesAccumulateAndMarksKeepFirstOccurrence() {
        AtomicLong now = new AtomicLong(0);
        RecordingRagTrace t = new RecordingRagTrace(now::get, null);
        t.stage(Stage.RETRIEVAL, 2_000_000);
        t.stage(Stage.RETRIEVAL, 3_000_000);
        now.set(7_000_000);
        t.streamMark(StreamMark.PROVIDER_FIRST_CHUNK);
        now.set(9_000_000);
        t.streamMark(StreamMark.PROVIDER_FIRST_CHUNK);
        t.finish();
        now.set(99_000_000);
        t.finish();
        TraceSnapshot s = t.snapshot();
        assertEquals(5L, s.stageMs().get(Stage.RETRIEVAL));
        assertEquals(7L, s.streamMarkMs().get(StreamMark.PROVIDER_FIRST_CHUNK));
        assertEquals(9L, s.totalMs());
        assertThrows(IllegalArgumentException.class, () -> t.stage(Stage.MODEL, -1));
    }

    @Test
    void firstOutcomeAndFailureWinAndDefaultsAreHonest() {
        RecordingRagTrace t = new RecordingRagTrace();
        TraceSnapshot empty = t.snapshot();
        assertEquals(UsageStatus.NOT_APPLICABLE, empty.chatUsage().status());
        assertEquals(UsageStatus.NOT_APPLICABLE, empty.embeddingUsage().status());
        assertEquals(0, empty.chatLogicalCalls());
        assertNull(empty.chatInputTokenBound());
        assertNull(empty.totalMs());
        t.outcome(Outcome.COMPLETED);
        t.outcome(Outcome.CANCELLED);
        t.failure("A");
        t.failure("B");
        assertEquals(Outcome.COMPLETED, t.snapshot().outcome());
        assertEquals("A", t.snapshot().failureCode());
    }

    // ---- issue A: logical calls are counted per invocation ----------------------------

    @Test
    void manyUsageUpdatesOfOneStreamingInvocationAreOneCall() {
        RecordingRagTrace t = new RecordingRagTrace();
        t.providerCallStarting(CallKind.CHAT, 500);
        t.chatUsage(UsageRecord.emptyUsage());          // all-zero placeholder chunks
        t.chatUsage(UsageRecord.emptyUsage());
        t.chatUsage(UsageRecord.chat(400, 50, 100, 10)); // usage-only terminal chunk
        t.chatUsage(UsageRecord.emptyUsage());          // a late placeholder never downgrades
        TraceSnapshot s = t.snapshot();
        assertEquals(1, s.chatLogicalCalls());
        assertEquals(UsageRecord.chat(400, 50, 100, 10), s.chatUsage());
        assertEquals(500L, s.chatInputTokenBound());
        assertEquals(0, s.accountingAnomalies());
    }

    @Test
    void missingThenReportedIsOneCallWithReportedUsage() {
        RecordingRagTrace t = new RecordingRagTrace();
        t.providerCallStarting(CallKind.CHAT, 10);
        t.chatUsage(UsageRecord.missing());
        t.chatUsage(UsageRecord.chat(5, 1, null, null));
        assertEquals(1, t.snapshot().chatLogicalCalls());
        assertEquals(UsageStatus.REPORTED, t.snapshot().chatUsage().status());
    }

    @Test
    void failureAfterInvocationStartIsOneCallWithUnknownUsage() {
        RecordingRagTrace t = new RecordingRagTrace();
        t.providerCallStarting(CallKind.EMBEDDING, 20);
        t.embeddingUsage(UsageRecord.embedding(12));
        t.providerCallStarting(CallKind.CHAT, 900);
        t.failure("LLM_UNAVAILABLE");
        t.outcome(Outcome.FAILED);
        TraceSnapshot s = t.snapshot();
        assertEquals(1, s.embeddingLogicalCalls());
        assertEquals(1, s.chatLogicalCalls());
        assertEquals(UsageStatus.MISSING, s.chatUsage().status());   // never zero
        assertNull(s.chatUsage().inputTokens());
    }

    @Test
    void noInvocationMeansZeroCallsAndUsageWithoutInvocationIsAnAnomaly() {
        RecordingRagTrace t = new RecordingRagTrace();
        t.chatUsage(UsageRecord.chat(5, 1, 0, 0));        // e.g. gate stopped the request
        t.chatUsage(UsageRecord.notApplicable());
        TraceSnapshot s = t.snapshot();
        assertEquals(0, s.chatLogicalCalls());
        assertEquals(UsageStatus.NOT_APPLICABLE, s.chatUsage().status());
        assertEquals(2, s.accountingAnomalies());
    }

    @Test
    void vetoedInvocationIsNotCountedAndPropagates() {
        RecordingRagTrace t = new RecordingRagTrace((kind, bound) -> {
            if (kind == CallKind.CHAT) {
                throw new IllegalStateException("budget");
            }
        });
        t.providerCallStarting(CallKind.EMBEDDING, 3);
        assertThrows(IllegalStateException.class, () -> t.providerCallStarting(CallKind.CHAT, 3));
        assertEquals(1, t.snapshot().embeddingLogicalCalls());
        assertEquals(0, t.snapshot().chatLogicalCalls());
        assertThrows(IllegalArgumentException.class, () -> t.providerCallStarting(CallKind.CHAT, 0));
    }

    @Test
    void recordsCandidatesWithoutTextOrIds() {
        RecordingRagTrace t = new RecordingRagTrace();
        t.rankedCandidates(List.of(new CandidateRef("src/A.java", 1, 9, "A.run", 1, 0.03)));
        t.sentExcerpts(List.of(new CandidateRef("src/A.java", 1, 9, "A.run", 1, null)));
        assertEquals("src/A.java", t.snapshot().rankedCandidates().get(0).path());
        assertEquals(1, t.snapshot().sentExcerpts().size());
        for (var c : CandidateRef.class.getRecordComponents()) {
            assertFalse(c.getName().toLowerCase().contains("id") && !c.getName().equals("rank"),
                    "CandidateRef must not carry database ids: " + c.getName());
            assertFalse(c.getName().toLowerCase().contains("content") || c.getName().toLowerCase().contains("text"));
        }
        assertThrows(IllegalArgumentException.class, () -> new CandidateRef(" ", 1, 1, null, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new CandidateRef("a", 1, 1, null, 0, null));
    }

    @Test
    void isThreadSafeUnderConcurrentWrites() throws Exception {
        RecordingRagTrace t = new RecordingRagTrace();
        t.providerCallStarting(CallKind.CHAT, 100);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 8; i++) {
            pool.submit(() -> {
                go.await();
                for (int j = 0; j < 1000; j++) {
                    t.stage(Stage.MODEL, 1_000);
                    t.chatUsage(UsageRecord.emptyUsage());
                    t.streamMark(StreamMark.SINK_FIRST_TOKEN);
                }
                return null;
            });
        }
        go.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertEquals(8L, t.snapshot().stageMs().get(Stage.MODEL));   // 8000 x 1000ns = 8ms
        assertEquals(1, t.snapshot().chatLogicalCalls());
    }

    @Test
    void usageRecordNeverInventsZeros() {
        assertEquals(UsageStatus.MISSING, UsageRecord.chat(null, 5, 0, 0).status());
        assertEquals(UsageStatus.EMPTY_USAGE, UsageRecord.chat(0, 0, 0, 0).status());
        assertNull(UsageRecord.chat(10, 2, null, null).cachedInputTokens());
        assertThrows(IllegalArgumentException.class,
                () -> new UsageRecord(1, null, null, null, UsageStatus.MISSING));
        assertThrows(IllegalArgumentException.class, () -> UsageRecord.chat(-1, 1, null, null));
    }

    @Test
    void springAiUsageMapping() {
        assertEquals(UsageStatus.MISSING, SpringAiUsage.chat(null).status());
        assertEquals(UsageStatus.EMPTY_USAGE, SpringAiUsage.chat(new EmptyUsage()).status());
        assertEquals(UsageStatus.EMPTY_USAGE, SpringAiUsage.chat(new DefaultUsage(0, 0, 0)).status());
        UsageRecord r = SpringAiUsage.chat(new DefaultUsage(100, 20, 120, null, 30L, null));
        assertEquals(UsageRecord.chat(100, 20, 30, null), r);
        assertNull(SpringAiUsage.chat(new DefaultUsage(100, 20, 120)).cachedInputTokens());  // unknown, not 0
        var nativeUsage = com.openai.models.completions.CompletionUsage.builder()
                .promptTokens(100).completionTokens(20).totalTokens(120)
                .promptTokensDetails(com.openai.models.completions.CompletionUsage.PromptTokensDetails.builder()
                        .cachedTokens(64).build())
                .completionTokensDetails(com.openai.models.completions.CompletionUsage.CompletionTokensDetails.builder()
                        .reasoningTokens(7).build())
                .build();
        assertEquals(UsageRecord.chat(100, 20, 64, 7),
                SpringAiUsage.chat(new DefaultUsage(100, 20, 120, nativeUsage)));
        assertEquals(UsageRecord.embedding(12), SpringAiUsage.embedding(new DefaultUsage(12, 0, 12)));
        assertEquals(UsageStatus.MISSING, SpringAiUsage.embedding(null).status());
    }

    @Test
    void promptBoundsCountExactUtf8Bytes() {
        assertEquals(0, PromptBounds.utf8Bytes(null));
        assertEquals(3, PromptBounds.utf8Bytes("abc"));
        assertEquals(2, PromptBounds.utf8Bytes("é"));
        assertEquals(3, PromptBounds.utf8Bytes("क"));          // Devanagari (Hinglish may include it)
        assertEquals(4, PromptBounds.utf8Bytes("😀"));
        String s = "Owner क é 😀 \u0000";
        assertEquals(s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, PromptBounds.utf8Bytes(s));
        assertEquals(3 + 2 + PromptBounds.CHAT_FRAMING_TOKENS, PromptBounds.chatInputTokens("abc", "é"));
        assertEquals(3 + PromptBounds.EMBEDDING_FRAMING_TOKENS, PromptBounds.embeddingInputTokens("abc"));
    }
}

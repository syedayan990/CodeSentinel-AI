package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.eval.answer.metrics.AnswerMetrics;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import io.github.syedayan990.codesentinel.rag.api.RagStreamEvent;
import io.github.syedayan990.codesentinel.rag.trace.RagTrace;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Test-only {@link RagStreamService.Sink} for the answer-quality evaluation.
 *
 * <p>Marks SINK_FIRST_TOKEN when the first non-empty post-gate token is handed to it and
 * STREAM_DONE when the terminal event is handed to it. This is in-process delivery to the
 * sink, not browser or network receipt.
 *
 * <p>The final answer text is used only to compute the lexical must-mention PROXY check and is
 * then dropped: {@link Terminal} carries no answer text.
 */
final class EvalSink implements RagStreamService.Sink {

    /** Terminal summary without any answer text. */
    record Terminal(boolean done, Boolean found, Boolean grounded, List<String> citedPaths,
                    List<String> citationRefs, Boolean mentionsAll, String failureCode, int tokenEvents) {
    }

    private final RagTrace trace;
    private final List<String> mustMention;
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile Terminal terminal;
    private volatile boolean sawToken;
    private volatile int tokens;
    private volatile boolean completed;

    EvalSink(RagTrace trace, List<String> mustMention) {
        this.trace = trace;
        this.mustMention = List.copyOf(mustMention);
    }

    @Override
    public void send(RagStreamEvent event) {
        if (event instanceof RagStreamEvent.Token t) {
            tokens++;
            if (!sawToken && t.t() != null && !t.t().isEmpty()) {
                sawToken = true;
                trace.streamMark(StreamMark.SINK_FIRST_TOKEN);
            }
        } else if (event instanceof RagStreamEvent.Done d) {
            trace.streamMark(StreamMark.STREAM_DONE);
            List<String> paths = d.citations().stream().map(Citation::filePath).distinct().toList();
            List<String> refs = d.citations().stream()
                    .map(c -> c.filePath() + ":" + c.startLine() + "-" + c.endLine()).toList();
            terminal = new Terminal(true, d.found(), d.grounded(), paths, refs,
                    AnswerMetrics.mentionsAll(d.answer(), mustMention), null, tokens);
        } else if (event instanceof RagStreamEvent.Failure f) {
            trace.streamMark(StreamMark.STREAM_DONE);
            terminal = new Terminal(false, null, null, List.of(), List.of(), null, f.code(), tokens);
        }
    }

    @Override
    public void complete() {
        completed = true;
        finished.countDown();
    }

    /** Waits for the transport to complete; false on timeout (the caller then cancels the stream). */
    boolean await(Duration timeout) throws InterruptedException {
        return finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Terminal event handed to the sink, or null when none was (cancelled / writer rejected). */
    Terminal terminal() {
        return terminal;
    }

    boolean completed() {
        return completed;
    }
}

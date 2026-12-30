package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EVALUATION-ONLY OkHttp application interceptor, registered through an
 * {@link OpenAiHttpClientBuilderCustomizer} bean that exists only in the isolated eval context.
 * Production HTTP/retry configuration is never touched.
 *
 * <p><b>Why it exists.</b> Spring AI 2.1.0 builds its OkHttp client with
 * {@code retryOnConnectionFailure(true)}; those silent connection-level re-sends happen below
 * application interceptors, so counting interceptor calls alone would NOT include them. This
 * guard closes that gap instead of claiming to count it:
 * <ul>
 *   <li>Each interceptor call is one SDK attempt (the openai-java RetryingHttpClient calls the
 *       HTTP client once per attempt, at most {@code maxRetries + 1} times; proven from the
 *       constructed ClientOptions).</li>
 *   <li>The request body is wrapped as {@code isOneShot() == true}, which makes OkHttp's
 *       RetryAndFollowUpInterceptor refuse to retry once sending has started; and the wrapper
 *       itself refuses a second transmission of the same body with an IOException. A request
 *       that never finished sending its body cannot be processed (or billed) by the provider.</li>
 *   <li>Only the two endpoints the evaluation uses are allowed; anything else fails before
 *       sending.</li>
 * </ul>
 * So billable transmissions per logical call are at most the SDK attempt count, and this guard
 * counts exactly those. The evaluation runs one logical call at a time, so counter deltas around
 * one unit are that unit's attempts.
 */
final class EvalHttpAttemptGuard implements Interceptor {

    private final AtomicInteger chatAttempts = new AtomicInteger();
    private final AtomicInteger embeddingAttempts = new AtomicInteger();
    private final AtomicInteger refusedResends = new AtomicInteger();

    /** The customizer to register as a bean in the eval context only. */
    OpenAiHttpClientBuilderCustomizer customizer() {
        return builder -> builder.interceptor(this);
    }

    static CallKind kindOf(Request request) {
        String path = request.url().encodedPath();
        if (path.endsWith("/embeddings")) {
            return CallKind.EMBEDDING;
        }
        if (path.endsWith("/chat/completions")) {
            return CallKind.CHAT;
        }
        return null;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        CallKind kind = kindOf(request);
        if (kind == null) {
            throw new IOException("Eval HTTP guard: endpoint not allowed in the evaluation");
        }
        // Counted before sending, so failed attempts count too.
        (kind == CallKind.CHAT ? chatAttempts : embeddingAttempts).incrementAndGet();
        RequestBody body = request.body();
        if (body != null) {
            request = request.newBuilder().method(request.method(), new OneShotBody(body)).build();
        }
        return chain.proceed(request);
    }

    int attempts(CallKind kind) {
        return (kind == CallKind.CHAT ? chatAttempts : embeddingAttempts).get();
    }

    int refusedResends() {
        return refusedResends.get();
    }

    /** Body that OkHttp may not re-send and that refuses a second transmission itself. */
    final class OneShotBody extends RequestBody {
        private final RequestBody delegate;
        private final AtomicInteger writes = new AtomicInteger();

        OneShotBody(RequestBody delegate) {
            this.delegate = delegate;
        }

        @Override
        public MediaType contentType() {
            return delegate.contentType();
        }

        @Override
        public long contentLength() throws IOException {
            return delegate.contentLength();
        }

        @Override
        public boolean isOneShot() {
            return true;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            if (writes.incrementAndGet() > 1) {
                refusedResends.incrementAndGet();
                throw new IOException("Eval HTTP guard: silent re-send of a request body refused");
            }
            delegate.writeTo(sink);
        }
    }
}

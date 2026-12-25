package in.CodeSentinel.CodeSentinel_AI.budget;

import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Daily token budget at the model boundary of the RAG chat client (Part 10 Stage 2), for {@code /api/chat}
 * (call) and {@code /api/chat/stream} (stream).
 *
 * <p>Order {@code HIGHEST_PRECEDENCE + 300}: inside the Part 9 output guard (+100) and input guard (+200), so a
 * question the input guard refuses costs nothing, and the reservation is sized on the request exactly as it
 * will be sent (after any input-guard rewrite).
 *
 * <p>RagService passes the authenticated user as advisor parameter {@link #USER_ID}. With the budget enabled a
 * request WITHOUT that parameter is refused (fail closed): no chat call can bypass accounting by omission.
 * The reservation is a conservative upper bound on the request ({@link TokenEstimates#upperBound}: messages with
 * roles and tool traffic, tool definitions, and the configured completion limit); it is settled once, at the
 * provider-reported total when available, else at the full reservation (failures, cancellations and streams
 * without usage are charged pessimistically).
 *
 * <p>Part 10 Stage E.2: before reserving, the request is checked by {@link RequestFeatureGuard} against the options
 * the provider will receive (ChatClient has already merged the model defaults with the request's options by the time
 * an advisor runs), and refused (503 {@code TOKEN_BUDGET_UNAVAILABLE}, no reservation, no provider call) when it
 * carries anything billable the reservation does not count. This path is text-only by design: tool callbacks are
 * refused, because ChatClient's tool-calling loop could make several provider calls under this one reservation, and
 * so are structured-output requests ({@code entity()}), whose format instructions or schema are added to the request
 * by Spring AI only AFTER this advisor has sized the reservation.
 */
public final class BudgetAdvisor implements CallAdvisor, StreamAdvisor {

    public static final String USER_ID = "codesentinel.budget.userId";
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 300;

    private final DailyTokenLedger ledger;
    private final int maxOutputTokens;

    public BudgetAdvisor(DailyTokenLedger ledger, int maxOutputTokens) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        if (maxOutputTokens < 1) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
        this.maxOutputTokens = maxOutputTokens;
    }

    @Override
    public String getName() {
        return "CodeSentinelBudget";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        if (!ledger.enabled()) {
            return chain.nextCall(request);
        }
        long userId = owner(request);
        requireAccountable(request, "chat");
        long estimate = estimate(request);
        DailyTokenLedger.Reservation reservation = ledger.reserve(userId, estimate, "chat");
        long charged = estimate;
        try {
            ChatClientResponse response = chain.nextCall(request);
            charged = TokenEstimates.chargedTokens(usage(response == null ? null : response.chatResponse()), estimate);
            return response;
        } finally {
            ledger.settle(reservation, charged);
        }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        if (!ledger.enabled()) {
            return chain.nextStream(request);
        }
        return Flux.defer(() -> {
            long userId = owner(request);
            requireAccountable(request, "chat-stream");
            long estimate = estimate(request);
            DailyTokenLedger.Reservation reservation = ledger.reserve(userId, estimate, "chat-stream");
            AtomicReference<Usage> reported = new AtomicReference<>();
            AtomicBoolean settled = new AtomicBoolean();
            // complete, error or cancel: exactly once, and BEFORE the terminal signal reaches the caller, so the
            // accounting is final when the caller observes the end of the stream
            Runnable settle = () -> {
                if (settled.compareAndSet(false, true)) {
                    ledger.settle(reservation, TokenEstimates.chargedTokens(reported.get(), estimate));
                }
            };
            return chain.nextStream(request)
                    .doOnNext(r -> {
                        Usage u = usage(r == null ? null : r.chatResponse());
                        if (TokenEstimates.chargedTokens(u, -1) > 0) {
                            reported.set(u);   // a usage-carrying chunk (usually the last) has the real figure
                        }
                    })
                    .doOnComplete(settle)
                    .doOnError(e -> settle.run())
                    .doOnCancel(settle);
        });
    }

    private static long owner(ChatClientRequest request) {
        Object v = request.context().get(USER_ID);
        if (v instanceof Number n && n.longValue() > 0) {
            return n.longValue();
        }
        throw new IllegalStateException("chat request has no budget owner");
    }

    /**
     * Part 10 Stage E.2: refuses (before any reservation or provider call) a request with billable content the
     * reservation would not count: see {@link RequestFeatureGuard}. No tool callbacks are counted on this path, so
     * any tool in the request is refused; a structured-output request is refused because Spring AI adds its format
     * instructions or schema after this advisor.
     */
    private void requireAccountable(ChatClientRequest request, String path) {
        List<String> structured = new ArrayList<>();
        for (ChatClientAttributes a : List.of(ChatClientAttributes.OUTPUT_FORMAT,
                ChatClientAttributes.STRUCTURED_OUTPUT_SCHEMA, ChatClientAttributes.STRUCTURED_OUTPUT_NATIVE)) {
            if (request.context().get(a.getKey()) != null) {
                structured.add("structured output (" + a.name() + ")");
            }
        }
        if (!structured.isEmpty()) {
            throw RequestFeatureGuard.refuse(path, structured);
        }
        Prompt prompt = request.prompt();
        RequestFeatureGuard.requireAccountable(path, prompt == null ? List.of() : prompt.getInstructions(),
                prompt == null ? null : prompt.getOptions(), maxOutputTokens, List.of());
    }

    /**
     * The daily reservation: a conservative UPPER BOUND on what this request can be billed (every message with its
     * role and tool traffic, any tool definitions in the request options, and the completion limit). See
     * {@link TokenEstimates#upperBound}.
     */
    private long estimate(ChatClientRequest request) {
        if (request.prompt() == null) {
            return TokenEstimates.upperBound(List.of(), List.of(), maxOutputTokens);
        }
        return TokenEstimates.upperBound(request.prompt().getInstructions(),
                TokenEstimates.toolDefinitions(request.prompt().getOptions()), maxOutputTokens);
    }

    private static Usage usage(ChatResponse response) {
        return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
    }
}

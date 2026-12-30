package io.github.syedayan990.codesentinel.e2e;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test-only stand-in for the OpenAI API (loopback, OS-assigned port), for the browser E2E harness. Spring AI 2.1 calls
 * it through the official OpenAI Java SDK (OkHttp): {@code POST {base}/embeddings} and {@code POST {base}/chat/completions}
 * (blocking and {@code stream:true} SSE). Matching is by path suffix, as in FakeOpenAiServer, because the SDK may add a
 * version segment.
 *
 * <p>Scripts (decided from the request, deterministic):
 * <ul>
 *   <li>reviewer (system prompt "a read-only reviewer"): one getPrDiff tool call, then the fixture's review JSON</li>
 *   <li>action drafter: one createIssue (or commentOnPr when the request asks for a comment), then DONE</li>
 *   <li>RAG chat: a question naming the ledger gets a grounded answer citing [1]; "slow" streams one chunk every
 *       500 ms for 30 s and records whether the client disconnected (cancellation); "explode" answers 500
 *       (LLM_UNAVAILABLE); anything else gets NOT_FOUND_IN_REPO</li>
 * </ul>
 * Usage is fixed: 10 tokens per embedding request, 400 + 60 per chat completion.
 */
public final class E2eFakeOpenAi implements AutoCloseable {

    public static final int CHAT_PROMPT_TOKENS = 400;
    public static final int CHAT_COMPLETION_TOKENS = 60;
    public static final int EMBEDDING_TOKENS = 10;

    public record Call(long seq, String at, String path, String kind, String fixture, boolean stream, String model,
                       int status, boolean clientDisconnected) {
    }

    private final HttpServer server;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    private final List<String> unexpected = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong seq = new AtomicLong();
    private final AtomicInteger ids = new AtomicInteger();
    private final AtomicInteger embeddingRequests = new AtomicInteger();
    private final AtomicInteger embeddingInputs = new AtomicInteger();

    public E2eFakeOpenAi() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "e2e-fake-openai");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public List<Call> calls() {
        synchronized (calls) {
            return List.copyOf(calls);
        }
    }

    public List<String> unexpected() {
        synchronized (unexpected) {
            return List.copyOf(unexpected);
        }
    }

    public int embeddingRequests() {
        return embeddingRequests.get();
    }

    public int embeddingInputs() {
        return embeddingInputs.get();
    }

    // ------------------------------------------------------------------ routing

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            byte[] body = ex.getRequestBody().readAllBytes();
            if (!"POST".equals(ex.getRequestMethod())) {
                unexpected.add(ex.getRequestMethod() + " " + path);
                send(ex, 404, "{\"error\":{\"message\":\"not found\"}}");
            } else if (path.endsWith("/embeddings")) {
                embeddings(ex, json.readTree(body));
            } else if (path.endsWith("/chat/completions")) {
                chat(ex, path, json.readTree(body));
            } else {
                unexpected.add("POST " + path);
                send(ex, 404, "{\"error\":{\"message\":\"not found\"}}");
            }
        } catch (RuntimeException e) {
            unexpected.add("error " + e.getClass().getSimpleName());
            try {
                send(ex, 500, "{\"error\":{\"message\":\"fake server error\"}}");
            } catch (IOException ignored) {
                // already answered
            }
        }
    }

    // ------------------------------------------------------------------ embeddings

    private void embeddings(HttpExchange ex, JsonNode req) throws IOException {
        embeddingRequests.incrementAndGet();
        List<String> inputs = new ArrayList<>();
        JsonNode input = req.get("input");
        if (input.isArray()) {
            input.forEach(n -> inputs.add(n.asString()));
        } else {
            inputs.add(input.asString());
        }
        embeddingInputs.addAndGet(inputs.size());
        int dims = req.has("dimensions") ? req.get("dimensions").asInt() : 1536;
        StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[");
        for (int i = 0; i < inputs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"object\":\"embedding\",\"index\":").append(i).append(",\"embedding\":[");
            float[] v = embed(inputs.get(i), dims);
            for (int d = 0; d < v.length; d++) {
                if (d > 0) {
                    sb.append(',');
                }
                sb.append(v[d]);
            }
            sb.append("]}");
        }
        sb.append("],\"model\":\"text-embedding-3-small\",\"usage\":{\"prompt_tokens\":").append(EMBEDDING_TOKENS)
                .append(",\"total_tokens\":").append(EMBEDDING_TOKENS).append("}}");
        send(ex, 200, sb.toString());
    }

    private static final String[] TOPICS = {"ledgerservice", "ledger", "petvalidator", "invoicejob"};

    /** Deterministic: strong topic dimensions plus hashed words, L2-normalised. */
    static float[] embed(String text, int dims) {
        float[] v = new float[dims];
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < TOPICS.length; i++) {
            if (t.contains(TOPICS[i])) {
                v[i] += 12;
            }
        }
        for (String w : t.split("[^a-z0-9]+")) {
            if (!w.isBlank()) {
                v[TOPICS.length + Math.floorMod(w.hashCode(), dims - TOPICS.length)] += 1;
            }
        }
        double norm = 0;
        for (float x : v) {
            norm += x * x;
        }
        norm = Math.sqrt(norm);
        if (norm == 0) {
            v[dims - 1] = 1;
            return v;
        }
        for (int i = 0; i < v.length; i++) {
            v[i] /= (float) norm;
        }
        return v;
    }

    // ------------------------------------------------------------------ chat

    private void chat(HttpExchange ex, String path, JsonNode req) throws IOException {
        StringBuilder system = new StringBuilder();
        StringBuilder user = new StringBuilder();
        StringBuilder all = new StringBuilder();
        boolean toolResultSeen = false;
        for (JsonNode m : req.get("messages")) {
            String role = m.get("role").asString();
            String content = text(m.get("content"));
            all.append(content).append('\n');
            if ("system".equals(role) || "developer".equals(role)) {
                system.append(content);
            } else if ("user".equals(role)) {
                user.append(content).append('\n');
            } else if ("tool".equals(role)) {
                toolResultSeen = true;
            }
        }
        boolean stream = req.has("stream") && req.get("stream").asBoolean();
        String model = req.has("model") ? req.get("model").asString() : null;
        String sys = system.toString().toLowerCase(Locale.ROOT);
        String everything = all.toString().toLowerCase(Locale.ROOT);
        E2eFixtures.Repo fixture = everything.contains("petclinic-attack") || everything.contains("petvalidator")
                ? E2eFixtures.ATTACK : E2eFixtures.LEDGER;

        if (sys.contains("a read-only reviewer")) {
            record(path, "review", fixture, stream, model, 200, false);
            if (!toolResultSeen) {
                toolCall(ex, "getPrDiff", "{\"prNumber\":" + fixture.pull().number() + "}");
            } else {
                text(ex, fixture.pull().reviewJson());
            }
            return;
        }
        if (sys.contains("action drafter")) {
            record(path, "draft", fixture, stream, model, 200, false);
            if (!toolResultSeen) {
                if (user.toString().toLowerCase(Locale.ROOT).contains("comment")) {
                    toolCall(ex, "commentOnPr", json.writeValueAsString(Map.of("prNumber", fixture.pull().number(),
                            "body", E2eFixtures.DRAFT_BODY)));
                } else {
                    toolCall(ex, "createIssue", json.writeValueAsString(Map.of("title", E2eFixtures.DRAFT_ISSUE_TITLE,
                            "body", E2eFixtures.DRAFT_BODY)));
                }
            } else {
                text(ex, "DONE");
            }
            return;
        }
        String question = question(user.toString()).toLowerCase(Locale.ROOT);
        if (question.contains("explode")) {
            record(path, "rag-fail", fixture, stream, model, 500, false);
            send(ex, 500, "{\"error\":{\"message\":\"scripted provider failure\",\"type\":\"server_error\"}}");
            return;
        }
        if (question.contains("slow")) {
            long callSeq = record(path, "rag-slow", fixture, stream, model, 200, false);
            boolean disconnected = streamSlow(ex);
            if (disconnected) {
                markDisconnected(callSeq);
            }
            return;
        }
        boolean grounded = question.contains("ledger");
        List<String> chunks = grounded ? E2eFixtures.LEDGER_ANSWER_CHUNKS : List.of("NOT_FOUND_IN_REPO");
        record(path, grounded ? "rag-grounded" : "rag-not-found", fixture, stream, model, 200, false);
        if (stream) {
            streamText(ex, chunks, 0);
        } else {
            text(ex, String.join("", chunks));
        }
    }

    private long record(String path, String kind, E2eFixtures.Repo fixture, boolean stream, String model, int status,
                        boolean disconnected) {
        long s = seq.incrementAndGet();
        if (calls.size() < 5000) {
            calls.add(new Call(s, Instant.now().toString(), path, kind, fixture.name(), stream, model, status, disconnected));
        }
        return s;
    }

    private void markDisconnected(long callSeq) {
        synchronized (calls) {
            for (int i = 0; i < calls.size(); i++) {
                Call c = calls.get(i);
                if (c.seq() == callSeq) {
                    calls.set(i, new Call(c.seq(), c.at(), c.path(), c.kind(), c.fixture(), c.stream(), c.model(), c.status(), true));
                }
            }
        }
    }

    /** The question inside the PromptBuilder envelope, or the whole user text. */
    private static String question(String user) {
        int open = user.lastIndexOf("<question>");
        int close = user.lastIndexOf("</question>");
        return open >= 0 && close > open ? user.substring(open + "<question>".length(), close) : user;
    }

    private static String text(JsonNode content) {
        if (content == null || content.isNull()) {
            return "";
        }
        if (content.isArray()) {
            StringBuilder sb = new StringBuilder();
            content.forEach(p -> sb.append(p.has("text") ? p.get("text").asString() : ""));
            return sb.toString();
        }
        return content.asString();
    }

    private void text(HttpExchange ex, String content) throws IOException {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        send(ex, 200, completion(message, "stop"));
    }

    private void toolCall(HttpExchange ex, String name, String arguments) throws IOException {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("arguments", arguments);
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", "call_" + ids.incrementAndGet());
        call.put("type", "function");
        call.put("function", fn);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", null);
        message.put("tool_calls", List.of(call));
        send(ex, 200, completion(message, "tool_calls"));
    }

    private String completion(Map<String, Object> message, String finish) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finish);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", "chatcmpl-e2e-" + ids.incrementAndGet());
        out.put("object", "chat.completion");
        out.put("created", 1_766_000_000L);
        out.put("model", "gpt-5.4-mini");
        out.put("choices", List.of(choice));
        out.put("usage", usage());
        return json.writeValueAsString(out);
    }

    private static Map<String, Object> usage() {
        return Map.of("prompt_tokens", CHAT_PROMPT_TOKENS, "completion_tokens", CHAT_COMPLETION_TOKENS,
                "total_tokens", CHAT_PROMPT_TOKENS + CHAT_COMPLETION_TOKENS);
    }

    /** Streams chunks; returns true if the client went away mid-stream. */
    private boolean streamText(HttpExchange ex, List<String> chunks, long delayMs) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        String id = "chatcmpl-e2e-" + ids.incrementAndGet();
        try (OutputStream out = ex.getResponseBody()) {
            for (String c : chunks) {
                writeEvent(out, chunk(id, Map.of("content", c), null));
                if (delayMs > 0) {
                    Thread.sleep(delayMs);
                }
            }
            writeEvent(out, chunk(id, Map.of(), "stop"));
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("id", id);
            u.put("object", "chat.completion.chunk");
            u.put("created", 1_766_000_000L);
            u.put("model", "gpt-5.4-mini");
            u.put("choices", List.of());
            u.put("usage", usage());
            writeEvent(out, json.writeValueAsString(u));
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            return false;
        } catch (IOException e) {
            return true;                                  // the application closed the connection
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private boolean streamSlow(HttpExchange ex) throws IOException {
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            chunks.add("`LedgerService` slow part " + i + ". ");
        }
        return streamText(ex, chunks, 500);
    }

    private String chunk(String id, Map<String, Object> delta, String finish) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("object", "chat.completion.chunk");
        out.put("created", 1_766_000_000L);
        out.put("model", "gpt-5.4-mini");
        out.put("choices", List.of(choice));
        return json.writeValueAsString(out);
    }

    private static void writeEvent(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}

package io.github.syedayan990.codesentinel.e2e;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * The E2E harness's protected, read-only window for the Node test runner. Loopback only, OS-assigned port, a random
 * per-run secret in {@code X-E2E-Inspection} (constant-time comparison), and it refuses anything that looks like a
 * browser request (Origin / Sec-Fetch-* headers) or a rebound Host header. It is not part of the application, not
 * behind the Vite proxy, and sends no CORS headers.
 *
 * <p>Only these fixed endpoints exist; there is no way to run arbitrary SQL or Redis commands:
 * <pre>
 * GET  /health                         liveness
 * GET  /journal/github                 fake GitHub requests (incl. write titles and bodies), unexpected routes
 * GET  /journal/openai                 fake OpenAI calls (kind, stream, disconnects), unexpected routes
 * GET  /egress                         refused outbound destinations and the startup self-test results
 * GET  /snapshot/db?login=e2e-...      predefined read-only queries for one seeded user
 * GET  /snapshot/db-global             row counts of a fixed table list
 * GET  /snapshot/redis                 SCAN of key names with type, PTTL, size; numeric values for budget and rate keys
 * POST /faults/github                  {"listRepos503":n,"write502":n,"writeDelayCount":n,"writeDelayMs":ms} (capped)
 * POST /faults/reset
 * POST /tokens/short-lived             mints a 20 s token for e2e-expiry into the owner-only hand-off file;
 *                                      the response never contains it
 * </pre>
 * Snapshots never include JWTs, GitHub tokens (oauth_tokens ciphertext is never selected), keys, or approval bodies
 * (only their SHA-256).
 */
final class E2eInspectionServer implements AutoCloseable {

    static final String HEADER = "X-E2E-Inspection";

    /** Fixed table list for global counts; names are constants, never request input. */
    static final List<String> TABLES = List.of("users", "oauth_tokens", "repos", "index_jobs", "code_chunks", "symbols",
            "agent_runs", "agent_steps", "approvals", "outbox", "audit_log", "answer_cache", "webhook_deliveries");

    private final HttpServer server;
    private final byte[] secret;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;
    private final RedisConnectionFactory redis;
    private final E2eFakeGitHub gitHub;
    private final E2eFakeOpenAi openAi;
    private final Map<String, String> selfTest;
    private final Function<String, Integer> shortTokenWriter;
    private final JsonMapper json = JsonMapper.builder().build();

    E2eInspectionServer(String secret, JdbcTemplate jdbc, PlatformTransactionManager tx, RedisConnectionFactory redis,
                        E2eFakeGitHub gitHub, E2eFakeOpenAi openAi, Map<String, String> selfTest,
                        Function<String, Integer> shortTokenWriter) throws IOException {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.jdbc = jdbc;
        this.readOnly = new TransactionTemplate(tx);
        this.readOnly.setReadOnly(true);
        this.redis = redis;
        this.gitHub = gitHub;
        this.openAi = openAi;
        this.selfTest = Map.copyOf(selfTest);
        this.shortTokenWriter = shortTokenWriter;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "e2e-inspection");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------ request handling

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!authorized(ex)) {
                send(ex, 403, Map.of("error", "forbidden"));
                return;
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            byte[] body = ex.getRequestBody().readAllBytes();
            Object result = switch (method + " " + path) {
                case "GET /health" -> Map.of("ok", true);
                case "GET /journal/github" -> Map.of("entries", gitHub.journal(), "unexpected", gitHub.unexpectedCount(),
                        "writes", gitHub.writeCount());
                case "GET /journal/openai" -> Map.of("calls", openAi.calls(), "unexpected", openAi.unexpected(),
                        "embeddingRequests", openAi.embeddingRequests(), "embeddingInputs", openAi.embeddingInputs());
                case "GET /egress" -> Map.of("violations", E2eEgressGuard.violations(), "selfTest", selfTest);
                case "GET /snapshot/db" -> userSnapshot(param(query, "login"));
                case "GET /snapshot/db-global" -> globalSnapshot();
                case "GET /snapshot/redis" -> redisSnapshot();
                case "POST /faults/github" -> faults(body);
                case "POST /faults/reset" -> {
                    gitHub.setFaults(0, 0, 0, 0);
                    yield Map.of("reset", true);
                }
                case "POST /tokens/short-lived" -> Map.of("written", true, "file", E2eHandoff.SHORT_TOKEN_FILE,
                        "expiresInSeconds", shortTokenWriter.apply(E2eFixtures.SHORT_TOKEN_USER));
                default -> null;
            };
            if (result == null) {
                send(ex, 404, Map.of("error", "unknown endpoint"));
            } else {
                send(ex, 200, result);
            }
        } catch (IllegalArgumentException e) {
            send(ex, 400, Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            send(ex, 500, Map.of("error", e.getClass().getSimpleName()));
        }
    }

    private boolean authorized(HttpExchange ex) {
        var h = ex.getRequestHeaders();
        if (h.containsKey("Origin") || h.containsKey("Sec-Fetch-Site") || h.containsKey("Sec-Fetch-Mode")) {
            return false;                                            // never usable from a browser page
        }
        String host = h.getFirst("Host");
        if (host == null || !(host.equals("127.0.0.1:" + port()) || host.equals("localhost:" + port()))) {
            return false;                                            // DNS-rebinding style Host
        }
        String given = h.getFirst(HEADER);
        return given != null && MessageDigest.isEqual(secret, given.getBytes(StandardCharsets.UTF_8));
    }

    private static String param(String query, String name) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            if (pair.startsWith(name + "=")) {
                return java.net.URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private Map<String, Object> faults(byte[] body) {
        JsonNode n = json.readTree(body);
        gitHub.setFaults(n.path("listRepos503").asInt(0), n.path("write502").asInt(0), n.path("writeDelayCount").asInt(0),
                n.path("writeDelayMs").asLong(0));
        return Map.of("listRepos503", gitHub.listRepos503.get(), "write502", gitHub.write502.get(),
                "writeDelayCount", gitHub.writeDelayCount.get(), "writeDelayMs", gitHub.writeDelayMs.get());
    }

    // ------------------------------------------------------------------ database (read-only, predefined)

    private Map<String, Object> userSnapshot(String login) {
        if (login == null || !login.matches("^e2e-[a-z]{1,20}$") || E2eFixtures.user(login).isEmpty()) {
            throw new IllegalArgumentException("login must be one of the seeded e2e users");
        }
        return readOnly.execute(status -> {
            Map<String, Object> out = new LinkedHashMap<>();
            List<Long> ids = jdbc.queryForList("SELECT id FROM users WHERE login = ?", Long.class, login);
            if (ids.size() != 1) {
                throw new IllegalArgumentException("user not seeded");
            }
            long id = ids.get(0);
            out.put("login", login);
            out.put("userId", id);
            out.put("oauthTokenScopes", jdbc.queryForList("SELECT scopes FROM oauth_tokens WHERE user_id = ?", String.class, id));
            out.put("repos", jdbc.queryForList("SELECT id, full_name, status, last_indexed_sha, is_private FROM repos"
                    + " WHERE user_id = ? ORDER BY id", id));
            out.put("indexJobs", jdbc.queryForList("SELECT id, repo_id, status, phase, mode, trigger_source, total_files,"
                    + " processed_files, chunks_created, commit_sha, error_message FROM index_jobs WHERE user_id = ? ORDER BY id", id));
            out.put("indexContent", jdbc.queryForList("SELECT r.id AS repo_id,"
                    + " (SELECT count(*) FROM code_chunks c WHERE c.repo_id = r.id) AS chunks,"
                    + " (SELECT count(*) FROM symbols s WHERE s.repo_id = r.id) AS symbols"
                    + " FROM repos r WHERE r.user_id = ? ORDER BY r.id", id));
            out.put("agentRuns", jdbc.queryForList("SELECT id::text AS id, run_kind, status, pr_number, steps_used, total_tokens,"
                    + " model, error_code, taint_labels::text AS taint_labels, (result IS NOT NULL) AS has_result"
                    + " FROM agent_runs WHERE user_id = ? ORDER BY created_at, id", id));
            out.put("agentSteps", jdbc.queryForList("SELECT s.run_id::text AS run_id, s.step_no, s.tool, s.status, s.error_code"
                    + " FROM agent_steps s JOIN agent_runs r ON r.id = s.run_id WHERE r.user_id = ? ORDER BY s.run_id, s.step_no", id));
            out.put("approvals", jdbc.queryForList("SELECT id::text AS id, run_id::text AS run_id, action_type, status, pr_number,"
                    + " title, encode(sha256(convert_to(body, 'UTF8')), 'hex') AS body_sha256,"
                    + " taint_labels::text AS taint_labels, risk_flags::text AS risk_flags, decided_at"
                    + " FROM approvals WHERE user_id = ? ORDER BY created_at, id", id));
            out.put("outbox", jdbc.queryForList("SELECT o.approval_id::text AS approval_id, o.status, o.attempts, o.external_url,"
                    + " o.last_error_code FROM outbox o JOIN approvals a ON a.id = o.approval_id WHERE a.user_id = ? ORDER BY o.id", id));
            out.put("audit", jdbc.queryForList("SELECT id, actor_type, action, target_type, target_id FROM audit_log"
                    + " WHERE actor_user_id = ?"
                    + " OR target_id IN (SELECT id::text FROM approvals WHERE user_id = ?)"
                    + " OR target_id IN (SELECT id::text FROM agent_runs WHERE user_id = ?) ORDER BY id", id, id, id));
            return out;
        });
    }

    private Map<String, Object> globalSnapshot() {
        return readOnly.execute(status -> {
            Map<String, Object> counts = new LinkedHashMap<>();
            for (String table : TABLES) {
                counts.put(table, jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class));   // fixed names only
            }
            return Map.of("counts", counts);
        });
    }

    // ------------------------------------------------------------------ Redis (read-only commands only)

    private Map<String, Object> redisSnapshot() {
        List<Map<String, Object>> keys = new ArrayList<>();
        try (RedisConnection c = redis.getConnection();
             Cursor<byte[]> cursor = c.keyCommands().scan(ScanOptions.scanOptions().match("*").count(500).build())) {
            while (cursor.hasNext() && keys.size() < 2000) {
                byte[] key = cursor.next();
                String name = new String(key, StandardCharsets.UTF_8);
                DataType type = c.keyCommands().type(key);
                Map<String, Object> k = new LinkedHashMap<>();
                k.put("key", name);
                k.put("type", type == null ? "none" : type.code());
                k.put("pttl", c.keyCommands().pTtl(key));
                boolean counter = name.startsWith("codesentinel:budget:") || name.startsWith("codesentinel:ratelimit:");
                if (type == DataType.LIST) {
                    k.put("size", c.listCommands().lLen(key));
                } else if (type == DataType.HASH) {
                    Map<byte[], byte[]> all = c.hashCommands().hGetAll(key);
                    k.put("size", all == null ? 0 : all.size());
                    if (counter && all != null) {
                        Map<String, String> numeric = new LinkedHashMap<>();
                        all.forEach((f, v) -> {
                            String value = new String(v, StandardCharsets.UTF_8);
                            if (value.matches("^-?[0-9]{1,18}$")) {
                                numeric.put(new String(f, StandardCharsets.UTF_8), value);
                            }
                        });
                        k.put("numericFields", numeric);
                    }
                } else if (type == DataType.STRING) {
                    byte[] v = c.stringCommands().get(key);
                    k.put("size", v == null ? 0 : v.length);
                    String value = v == null ? "" : new String(v, StandardCharsets.UTF_8);
                    if (counter && value.matches("^-?[0-9]{1,18}$")) {
                        k.put("value", Long.parseLong(value));
                    }
                }
                keys.add(k);
            }
        }
        keys.sort((a, b) -> ((String) a.get("key")).compareTo((String) b.get("key")));
        return Map.of("keys", keys);
    }

    // ------------------------------------------------------------------ output

    private void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}

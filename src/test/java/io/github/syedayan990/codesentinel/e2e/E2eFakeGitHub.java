package io.github.syedayan990.codesentinel.e2e;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test-only stand-in for the GitHub REST API (loopback, OS-assigned port), for the browser E2E harness. Separate
 * from the HTTP IT fake (FakeGitHubServer), which stays untouched. Routes follow the production clients exactly:
 * <ul>
 *   <li>github/GitHubClient: {@code GET /user/repos?visibility=public&per_page=50&page&sort=updated},
 *       {@code /repos/{o}/{r}}, {@code /commits/{branch}}, {@code /git/trees/{sha}?recursive=1},
 *       {@code /git/blobs/{sha}}, {@code /compare/{base}...{head}}</li>
 *   <li>agent/github/GitHubPrClient: {@code /pulls/{n}} (JSON, or diff for application/vnd.github.diff),
 *       {@code /pulls/{n}/files?per_page&page}, {@code /contents/{path}?ref=} (raw)</li>
 *   <li>action/GitHubActionClient: {@code GET /user} (X-OAuth-Scopes), {@code POST /issues},
 *       {@code POST /issues/{n}/comments}, marker searches {@code GET /issues?state=all...} and
 *       {@code GET /issues/{n}/comments?since...}</li>
 * </ul>
 * Every request is journaled (method, path, query, fake identity, status, and the full title/body of writes); any
 * other route is a 404 recorded as UNEXPECTED. Faults are set only through the protected inspection server.
 */
public final class E2eFakeGitHub implements AutoCloseable {

    public record Entry(long seq, String at, String method, String path, String query, String identity, int status,
                        String writeKind, String writeTitle, String writeBody, boolean unexpected) {
    }

    record Created(long id, int number, String body, String htmlUrl) {
    }

    private static final Pattern REPO = Pattern.compile("^/repos/([^/]+)/([^/]+)(/.*)?$");

    private final HttpServer server;
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong seq = new AtomicLong();
    private final List<Entry> journal = Collections.synchronizedList(new ArrayList<>());
    /** fullName -> issues created by approvals (used by the marker search). */
    private final Map<String, List<Created>> issues = new ConcurrentHashMap<>();
    /** fullName#pr -> comments created by approvals. */
    private final Map<String, List<Created>> comments = new ConcurrentHashMap<>();
    private final AtomicInteger numbers = new AtomicInteger(100);
    private final AtomicLong ids = new AtomicLong(990_000);

    // faults (set via the inspection server)
    final AtomicInteger listRepos503 = new AtomicInteger();
    final AtomicInteger write502 = new AtomicInteger();
    final AtomicInteger writeDelayCount = new AtomicInteger();
    final AtomicLong writeDelayMs = new AtomicLong();

    public E2eFakeGitHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "e2e-fake-github");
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

    public List<Entry> journal() {
        synchronized (journal) {
            return List.copyOf(journal);
        }
    }

    public long unexpectedCount() {
        return journal().stream().filter(Entry::unexpected).count();
    }

    public long writeCount() {
        return journal().stream().filter(e -> !"GET".equals(e.method())).count();
    }

    public void setFaults(int listRepos503Count, int write502Count, int delayCount, long delayMs) {
        listRepos503.set(clamp(listRepos503Count, 10));
        write502.set(clamp(write502Count, 10));
        writeDelayCount.set(clamp(delayCount, 5));
        writeDelayMs.set(Math.max(0, Math.min(60_000, delayMs)));
    }

    private static int clamp(int v, int max) {
        return Math.max(0, Math.min(max, v));
    }

    // ------------------------------------------------------------------ routing

    private void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        String query = ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery();
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        Optional<E2eFixtures.User> user = auth != null && auth.startsWith("Bearer ")
                ? E2eFixtures.userByToken(auth.substring(7)) : Optional.empty();
        String identity = user.map(E2eFixtures.User::login).orElse(auth == null ? "anonymous" : "unknown-token");
        byte[] body = ex.getRequestBody().readAllBytes();
        try (ex) {
            if (user.isEmpty()) {
                record(method, path, query, identity, 401, null, null, null, false);
                send(ex, 401, "application/json", "{\"message\":\"Bad credentials\"}");
                return;
            }
            route(ex, method, path, query, identity, user.get(), body);
        } catch (RuntimeException e) {
            record(method, path, query, identity, 500, null, null, null, true);
            send(ex, 500, "application/json", "{\"message\":\"fake server error\"}");
        }
    }

    private void route(HttpExchange ex, String method, String path, String query, String identity, E2eFixtures.User user,
                       byte[] body) throws IOException {
        Map<String, String> q = params(query);
        if ("GET".equals(method) && "/user".equals(path)) {
            ex.getResponseHeaders().set("X-OAuth-Scopes", user.scopes());
            reply(ex, method, path, query, identity, 200, json(Map.of("login", user.login(), "id", user.githubId())));
            return;
        }
        if ("GET".equals(method) && "/user/repos".equals(path)) {
            if (listRepos503.get() > 0 && listRepos503.getAndDecrement() > 0) {
                reply(ex, method, path, query, identity, 503, "{\"message\":\"Service Unavailable\"}");
                return;
            }
            List<Map<String, Object>> list = new ArrayList<>();
            if ("1".equals(q.getOrDefault("page", "1"))) {
                for (E2eFixtures.Repo r : E2eFixtures.REPOS) {
                    list.add(repoJson(r));
                }
            }
            reply(ex, method, path, query, identity, 200, json(list));
            return;
        }
        Matcher m = REPO.matcher(path);
        if (!m.matches()) {
            unexpected(ex, method, path, query, identity);
            return;
        }
        Optional<E2eFixtures.Repo> found = E2eFixtures.repo(m.group(1), m.group(2));
        if (found.isEmpty()) {
            record(method, path, query, identity, 404, null, null, null, false);
            send(ex, 404, "application/json", "{\"message\":\"Not Found\"}");
            return;
        }
        E2eFixtures.Repo repo = found.get();
        String rest = m.group(3) == null ? "" : m.group(3);
        E2eFixtures.Pull pull = repo.pull();

        if ("GET".equals(method) && rest.isEmpty()) {
            reply(ex, method, path, query, identity, 200, json(repoJson(repo)));
        } else if ("GET".equals(method) && rest.equals("/commits/main")) {
            reply(ex, method, path, query, identity, 200, json(Map.of("sha", repo.baseSha())));
        } else if ("GET".equals(method) && rest.equals("/git/trees/" + repo.baseSha())) {
            List<Map<String, Object>> tree = new ArrayList<>();
            repo.baseFiles().forEach((p, c) -> tree.add(Map.of("path", p, "type", "blob", "sha", E2eFixtures.blobSha(repo, p),
                    "size", c.getBytes(StandardCharsets.UTF_8).length)));
            reply(ex, method, path, query, identity, 200, json(Map.of("sha", repo.baseSha(), "tree", tree, "truncated", false)));
        } else if ("GET".equals(method) && rest.startsWith("/git/blobs/")) {
            String sha = rest.substring("/git/blobs/".length());
            Optional<String> file = repo.baseFiles().keySet().stream().filter(p -> E2eFixtures.blobSha(repo, p).equals(sha)).findFirst();
            if (file.isEmpty()) {
                record(method, path, query, identity, 404, null, null, null, false);
                send(ex, 404, "application/json", "{\"message\":\"Not Found\"}");
            } else {
                String content = repo.baseFiles().get(file.get());
                reply(ex, method, path, query, identity, 200, json(Map.of("sha", sha, "encoding", "base64",
                        "content", Base64.getMimeEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)),
                        "size", content.getBytes(StandardCharsets.UTF_8).length)));
            }
        } else if ("GET".equals(method) && rest.startsWith("/compare/")) {
            // the fixtures never change their default branch: an incremental re-index sees no changes
            reply(ex, method, path, query, identity, 200, json(Map.of("status", "identical", "ahead_by", 0, "behind_by", 0,
                    "total_commits", 0, "files", List.of())));
        } else if (pull != null && "GET".equals(method) && rest.equals("/pulls/" + pull.number())) {
            String accept = ex.getRequestHeaders().getFirst("Accept");
            if (accept != null && accept.contains("diff")) {
                reply(ex, method, path, query, identity, 200, "text/plain", pull.diff());
            } else {
                reply(ex, method, path, query, identity, 200, json(Map.of("number", pull.number(), "state", "open",
                        "head", Map.of("sha", pull.headSha(), "ref", pull.headRef()),
                        "base", Map.of("sha", repo.baseSha(), "ref", "main"),
                        "changed_files", pull.changedFiles().size())));
            }
        } else if (pull != null && "GET".equals(method) && rest.equals("/pulls/" + pull.number() + "/files")) {
            List<Map<String, Object>> files = new ArrayList<>();
            if ("1".equals(q.getOrDefault("page", "1"))) {
                pull.changedFiles().forEach(f -> files.add(Map.of("filename", f, "status", "modified")));
            }
            reply(ex, method, path, query, identity, 200, json(files));
        } else if ("GET".equals(method) && rest.startsWith("/contents/")) {
            String file = URLDecoder.decode(rest.substring("/contents/".length()), StandardCharsets.UTF_8);
            String ref = q.get("ref");
            Map<String, String> files = pull != null && pull.headSha().equals(ref) ? pull.headFiles() : repo.baseFiles();
            String content = files.get(file);
            if (content == null) {
                record(method, path, query, identity, 404, null, null, null, false);
                send(ex, 404, "application/json", "{\"message\":\"Not Found\"}");
            } else {
                reply(ex, method, path, query, identity, 200, "application/vnd.github.raw", content);
            }
        } else if ("POST".equals(method) && rest.equals("/issues")) {
            write(ex, method, path, query, identity, repo, "ISSUE", body, issues.computeIfAbsent(repo.fullName(), k -> syncList()),
                    "/issues/");
        } else if ("GET".equals(method) && rest.equals("/issues")) {
            List<Map<String, Object>> page = new ArrayList<>();
            if ("1".equals(q.getOrDefault("page", "1"))) {
                for (Created c : List.copyOf(issues.getOrDefault(repo.fullName(), List.of()))) {
                    page.add(itemJson(c));
                }
            }
            reply(ex, method, path, query, identity, 200, json(page));
        } else if (pull != null && "POST".equals(method) && rest.equals("/issues/" + pull.number() + "/comments")) {
            write(ex, method, path, query, identity, repo, "COMMENT", body,
                    comments.computeIfAbsent(repo.fullName() + "#" + pull.number(), k -> syncList()),
                    "/pull/" + pull.number() + "#issuecomment-");
        } else if (pull != null && "GET".equals(method) && rest.equals("/issues/" + pull.number() + "/comments")) {
            List<Map<String, Object>> page = new ArrayList<>();
            if ("1".equals(q.getOrDefault("page", "1"))) {
                for (Created c : List.copyOf(comments.getOrDefault(repo.fullName() + "#" + pull.number(), List.of()))) {
                    page.add(itemJson(c));
                }
            }
            reply(ex, method, path, query, identity, 200, json(page));
        } else {
            unexpected(ex, method, path, query, identity);
        }
    }

    /**
     * A write: 502 faults answer without creating anything; a delay fault creates the item FIRST (as GitHub would
     * commit it) and answers late, past the client's 20 s read timeout, so the outbox retry must find it by marker.
     */
    private void write(HttpExchange ex, String method, String path, String query, String identity, E2eFixtures.Repo repo,
                       String kind, byte[] body, List<Created> store, String urlInfix) throws IOException {
        JsonNode req = json.readTree(body);
        String title = req.has("title") ? req.get("title").asString() : null;
        String text = req.has("body") ? req.get("body").asString() : null;
        if (write502.get() > 0 && write502.getAndDecrement() > 0) {
            record(method, path, query, identity, 502, kind, title, text, false);
            send(ex, 502, "application/json", "{\"message\":\"Bad Gateway\"}");
            return;
        }
        int number = numbers.incrementAndGet();
        long id = ids.incrementAndGet();
        String url = E2eFixtures.LINK_HOST + repo.fullName() + urlInfix + ("ISSUE".equals(kind) ? number : id);
        Created created = new Created(id, number, text, url);
        store.add(created);
        boolean delayed = writeDelayCount.get() > 0 && writeDelayCount.getAndDecrement() > 0;
        record(method, path, query, identity, 201, kind, title, text, false);
        if (delayed) {
            try {
                Thread.sleep(writeDelayMs.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            send(ex, 201, "application/json", json(itemJson(created)));
        } catch (IOException e) {
            // the client gave up (timeout): the item still exists, exactly like a slow GitHub
        }
    }

    private Map<String, Object> repoJson(E2eFixtures.Repo r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("full_name", r.fullName());
        m.put("default_branch", "main");
        m.put("private", false);
        m.put("description", r.description());
        m.put("html_url", r.htmlUrl());
        return m;
    }

    private static Map<String, Object> itemJson(Created c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("number", c.number());
        m.put("html_url", c.htmlUrl());
        m.put("body", c.body());
        return m;
    }

    private static <T> List<T> syncList() {
        return Collections.synchronizedList(new ArrayList<>());
    }

    private void unexpected(HttpExchange ex, String method, String path, String query, String identity) throws IOException {
        record(method, path, query, identity, 404, null, null, null, true);
        send(ex, 404, "application/json", "{\"message\":\"Not Found\"}");
    }

    private void reply(HttpExchange ex, String method, String path, String query, String identity, int status, String body)
            throws IOException {
        reply(ex, method, path, query, identity, status, "application/json", body);
    }

    private void reply(HttpExchange ex, String method, String path, String query, String identity, int status, String type,
                       String body) throws IOException {
        record(method, path, query, identity, status, null, null, null, false);
        send(ex, status, type, body);
    }

    private void record(String method, String path, String query, String identity, int status, String kind, String title,
                        String body, boolean unexpected) {
        if (journal.size() < 5000) {
            journal.add(new Entry(seq.incrementAndGet(), Instant.now().toString(), method, path, query, identity, status, kind,
                    title, body, unexpected));
        }
    }

    private String json(Object value) {
        return json.writeValueAsString(value);
    }

    private static Map<String, String> params(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return out;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}

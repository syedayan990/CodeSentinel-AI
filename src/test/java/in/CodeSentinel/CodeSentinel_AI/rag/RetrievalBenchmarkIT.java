package in.CodeSentinel.CodeSentinel_AI.rag;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OPT-IN retrieval and not-found-gate benchmark against the real PostgreSQL/pgvector index.
 * Not part of {@code mvnw test} (the {@code *IT} suffix is outside Surefire's default includes).
 *
 * <p><b>Explicit opt-in (Phase 1A).</b> The class is DISABLED unless {@code -Dcodesentinel.benchmark.live=true}
 * ({@link #OPT_IN}); JUnit skips it before any test method runs, so a default run never opens a database
 * connection. Credentials in the environment ({@code DB_USERNAME} / {@code DB_PASSWORD}) are NOT an authorization.
 * There is no default database: {@code -Dbenchmark.jdbc-url} must name the target explicitly ({@link Gate}). Paid
 * question embeddings need BOTH {@code -Dbenchmark.embed=true} and the separate paid authorization
 * {@code -Dcodesentinel.benchmark.paid-embeddings=true}; {@code benchmark.embed=true} alone is refused.
 *
 * <pre>
 *   .\mvnw.cmd -o test -Dtest=RetrievalBenchmarkIT -Dsurefire.failIfNoSpecifiedTests=false "-Dcodesentinel.benchmark.live=true" "-Dbenchmark.jdbc-url=jdbc:postgresql://HOST:PORT/DB" "-Dbenchmark.split=TUNE"
 *   .\mvnw.cmd -o test -Dtest=RetrievalBenchmarkIT -Dsurefire.failIfNoSpecifiedTests=false "-Dcodesentinel.benchmark.live=true" "-Dbenchmark.jdbc-url=jdbc:postgresql://HOST:PORT/DB" "-Dbenchmark.split=HOLDOUT" "-Dbenchmark.frozenFingerprint=<hash printed by TUNE>"
 * </pre>
 *
 * <p><b>Data.</b> Labelled in-repository questions (relevant = method symbols whose bodies
 * answer them, chosen by reading the indexed code before any retrieval run), general
 * out-of-repository probes, and hard negatives (gateway-style features the repository does
 * not implement). Every item carries a fixed TUNE / HOLDOUT split.
 *
 * <p><b>Validation</b> ({@link #datasetIsValidAgainstTheIndex}, no embeddings needed): every
 * label exists in exactly one file; every negative has 2+ absence terms, each absent from the
 * full-text index, from chunk text (substring) and from symbol names / file paths. Negatives
 * that a dependency or configuration alone could provide are only counted when a source
 * checkout is verified (exact indexed commit, clean tree, every indexed file and chunk found
 * verbatim) and its build files do not declare the dependency; otherwise they are EXCLUDED.
 *
 * <p><b>Protocol.</b> Parameters may only be tuned on TUNE. A run prints a fingerprint of the
 * gate rules and word lists, the gate/retrieval source files, the dataset (labels and splits),
 * the indexed commit, the embedding model and the app.rag.* values. HOLDOUT refuses to run
 * unless {@code -Dbenchmark.frozenFingerprint} equals the current fingerprint.
 *
 * <p><b>Safety.</b> Database access is read-only ({@code default_transaction_read_only=on}).
 * Question embeddings come from a cache under {@code target/}; missing ones are computed only
 * with {@code -Dbenchmark.embed=true} and OPENAI_API_KEY (paid), otherwise the metrics test
 * is reported as not run. Nothing is faked.
 */
@EnabledIfSystemProperty(named = RetrievalBenchmarkIT.OPT_IN, matches = "true")
class RetrievalBenchmarkIT {

    /** Explicit opt-in; without it JUnit skips the whole class before any database access. */
    static final String OPT_IN = "codesentinel.benchmark.live";
    /** The benchmark database; REQUIRED after opt-in, there is no default. */
    static final String JDBC_URL = "benchmark.jdbc-url";
    static final String EMBED = "benchmark.embed";
    /** Separate authorization for paid embedding calls; {@link #EMBED} alone is refused. */
    static final String PAID_EMBEDDINGS = "codesentinel.benchmark.paid-embeddings";
    /** DataSources created by this class (for the gate tests: must stay 0 without opt-in). */
    static final AtomicInteger CONNECTION_ATTEMPTS = new AtomicInteger();

    /** The benchmark's authorization, from system properties only (never from environment credentials). */
    record Gate(boolean optedIn, String jdbcUrl, boolean embed, boolean paidEmbeddings) {

        static Gate from(UnaryOperator<String> property) {
            return new Gate("true".equals(property.apply(OPT_IN)), property.apply(JDBC_URL),
                    "true".equals(property.apply(EMBED)), "true".equals(property.apply(PAID_EMBEDDINGS)));
        }

        /** The explicitly configured database URL; refuses without opt-in or without an explicit URL. */
        String requireJdbcUrl() {
            if (!optedIn) {
                throw new IllegalStateException("RetrievalBenchmarkIT is not enabled: pass -D" + OPT_IN + "=true");
            }
            if (jdbcUrl == null || jdbcUrl.isBlank()) {
                throw new IllegalStateException("No benchmark database: pass -D" + JDBC_URL
                        + "=jdbc:postgresql://HOST:PORT/DB explicitly (there is no default)");
            }
            if (!jdbcUrl.strip().startsWith("jdbc:postgresql://")) {
                throw new IllegalStateException("-D" + JDBC_URL + " must be a jdbc:postgresql:// URL");
            }
            return jdbcUrl.strip();
        }

        /** True only with opt-in, -Dbenchmark.embed=true AND the separate paid authorization. */
        boolean paidEmbeddingsAuthorized() {
            if (embed && !paidEmbeddings) {
                throw new IllegalStateException("-D" + EMBED + "=true makes PAID embedding calls and also needs -D"
                        + PAID_EMBEDDINGS + "=true; refusing");
            }
            return optedIn && embed && paidEmbeddings;
        }
    }

    static final String DEFAULT_REPO = "syedayan990/FluxGateShield";
    static final Path DEFAULT_CACHE = Path.of("target/retrieval-benchmark/question-embeddings.json");

    enum Split { TUNE, HOLDOUT }

    enum Kind { POSITIVE, GENERAL_NEGATIVE, HARD_NEGATIVE }

    /**
     * One benchmark item. {@code relevant}: labelled symbols (positives only).
     * {@code absenceTerms}: terms that must be absent (negatives only).
     * {@code dependencyPatterns}: build-file patterns (groupId/artifactId fragments) for
     * negatives that a dependency or configuration alone could provide; empty = code-only.
     */
    record Item(String question, Split split, Kind kind, Set<String> relevant,
                List<String> absenceTerms, List<String> dependencyPatterns) {

        boolean dependencyBased() {
            return !dependencyPatterns.isEmpty();
        }
    }

    private static Item pos(Split s, String q, String... relevant) {
        return new Item(q, s, Kind.POSITIVE, new LinkedHashSet<>(List.of(relevant)), List.of(), List.of());
    }

    private static Item general(Split s, String q, String... absent) {
        return new Item(q, s, Kind.GENERAL_NEGATIVE, Set.of(), List.of(absent), List.of());
    }

    private static Item hard(Split s, String q, String... absent) {
        return new Item(q, s, Kind.HARD_NEGATIVE, Set.of(), List.of(absent), List.of());
    }

    private static Item hardDependency(Split s, String q, List<String> absent, List<String> dependencyPatterns) {
        return new Item(q, s, Kind.HARD_NEGATIVE, Set.of(), absent, dependencyPatterns);
    }

    private static final Split T = Split.TUNE;
    private static final Split H = Split.HOLDOUT;

    static final List<Item> BENCHMARK = List.of(
            // ---- in-repository: Gateway policies ------------------------------------------------
            pos(T, "How does the gateway decide whether a client IP address is allowed to call a route?",
                    "IpFilterService.check", "IpFilterService.matchesAny", "IpFilterService.Cidr.contains"),
            pos(H, "How is a CIDR range matched against the client address, including IPv4 versus IPv6?",
                    "IpFilterService.Cidr.contains", "IpFilterService.Cidr.parse"),
            pos(T, "When does a circuit breaker open, and how does it move to half-open?",
                    "CircuitBreakerRegistry.Breaker.allow", "CircuitBreakerRegistry.Breaker.failure",
                    "CircuitBreakerRegistry.allow"),
            pos(T, "How are requests limited per minute for a caller using Redis?", "RateLimitingService.check"),
            pos(H, "How are consumer quotas enforced and when does a quota window reset?",
                    "QuotaService.check", "QuotaService.secondsUntilReset"),
            pos(T, "Which responses are stored in the response cache and how is the cache key built?",
                    "ResponseCacheService.cacheable", "ResponseCacheService.key", "ResponseCacheService.store"),
            pos(H, "How does the gateway prevent requests to private or internal backend addresses?",
                    "TargetAddressGuard.check", "TargetAddressGuard.isNonPublic", "TargetAddressGuard.isInternalName"),
            pos(T, "How are API keys and JWT bearer tokens used to authenticate consumers?",
                    "ConsumerAuthService.authenticate", "ConsumerAuthService.byApiKey", "ConsumerAuthService.byJwt"),
            pos(H, "How is the backend chosen for canary and blue-green routing?",
                    "UpstreamSelector.candidates", "UpstreamSelector.goesToCanary"),
            pos(T, "How does the web application firewall inspect requests and decode encoded input?",
                    "WafService.inspect", "WafService.normalize"),
            pos(T, "How are CORS preflight requests answered or rejected?",
                    "CorsPolicyService.preflight", "CorsPolicyService.isPreflight"),
            pos(H, "How does the bulkhead limit concurrent requests per route?", "BulkheadService.acquire"),
            pos(T, "How are JSON request body transformation rules applied?",
                    "BodyTransformService.apply", "BodyTransformService.applyFieldRule"),
            pos(T, "How is the target URL built from the route prefix and the request path?",
                    "TargetUrlBuilder.build", "TargetUrlBuilder.remainder"),
            pos(H, "How are secrets masked in Redis error messages before logging?",
                    "RedisFailures.safe", "RedisFailures.describe"),
            pos(T, "What does IdempotencyService.begin do when the same Idempotency-Key is reused with a different body?",
                    "IdempotencyService.begin"),
            pos(H, "How does TraceContext.childTraceparent build the traceparent header for the backend call?",
                    "TraceContext.childTraceparent"),
            pos(T, "How are upstream health checks scheduled and how is an unhealthy backend detected?",
                    "UpstreamHealthChecker.checkAll", "UpstreamHealthChecker.check"),
            // ---- in-repository: Gateway request path and configuration ------------------------------
            pos(T, "How does the gateway load routes and consumers from the management API and refresh them periodically?",
                    "GatewayConfigurationLoader.refresh", "GatewayConfigurationLoader.scheduledRefresh"),
            pos(H, "How does the gateway client log in to the management API and renew its token before it expires?",
                    "ManagementApiClient.ensureToken", "ManagementApiClient.authenticate"),
            pos(T, "How does the route registry pick the best matching route and handle header-based API versions?",
                    "RouteRegistry.find"),
            pos(T, "Which request headers are copied to the backend and which forwarding headers are added?",
                    "ProxyService.copyRequestHeaders", "ProxyService.addForwardingHeaders"),
            pos(H, "How does the gateway retry a failed backend call with a pause between attempts?",
                    "UpstreamCaller.execute", "UpstreamCaller.pause"),
            pos(T, "How does the gateway enforce a maximum request body size for a route?",
                    "GatewayService.bodyLimit", "GatewayService.readBody"),
            pos(H, "How is the correlation id reused or created for each gateway request?", "GatewayService.correlationId"),
            pos(T, "How are rate limit headers added to the gateway response?", "GatewayService.rateLimitHeaders"),
            pos(T, "How are traffic events published to Kafka after a request?", "TrafficEventPublisher.publish"),
            pos(H, "How does a Kafka configuration change event trigger a reload of the gateway configuration?",
                    "ConfigurationEventConsumer.configurationChange"),
            pos(T, "How does the upstream health registry mark a backend down after repeated failures?",
                    "UpstreamHealthRegistry.recordFailure", "UpstreamHealthRegistry.isHealthy"),
            pos(H, "How are route header rules applied to request or response headers?", "HeaderRuleService.apply"),
            pos(T, "How does the gateway stream a backend response to the client chunk by chunk?",
                    "GatewayService.toClientStreaming", "ProxyService.forwardStreaming"),
            // ---- in-repository: Analytics ----------------------------------------------------------
            pos(T, "How are duplicate traffic events ignored when they are ingested into analytics?",
                    "TrafficIngestionService.ingest"),
            pos(H, "How is the 95th percentile latency estimated from latency buckets?", "MetricTotals.p95LatencyMs"),
            pos(T, "How is the chart bucket size chosen for a time range?", "TimeRange.suggestedBucketMinutes"),
            pos(H, "How is a time range like 24h parsed into a start and end?", "TimeRange.lastPeriod"),
            pos(T, "How are Mongo indexes and request log retention created at analytics startup?",
                    "MongoIndexInitializer.run", "MongoIndexInitializer.create"),
            pos(H, "How does the analytics service decide which organization a caller may query?",
                    "AnalyticsScopeService.resolveOrganization"),
            pos(T, "How are recent request logs filtered by correlation id, route and outcome?",
                    "AnalyticsQueryService.recentLogs"),
            // ---- in-repository: Management -------------------------------------------------------
            pos(T, "How are failed login attempts limited per user and per IP address?",
                    "LoginAttemptLimiter.checkAllowed", "LoginAttemptLimiter.recordFailure"),
            pos(H, "How are new API keys generated and stored for a consumer?",
                    "ConsumerService.createKey", "ConsumerService.generateKey", "ConsumerService.sha256"),
            pos(T, "How does the management service find the organization of the signed-in tenant user?",
                    "TenantContextService.getOrganization"),
            pos(H, "How are route configuration versions saved as snapshots when a route changes?", "RouteService.saveVersion"),
            pos(T, "How are unknown JSON fields in route policies rejected with a 400 error?",
                    "RoutePolicyValidator.rejectUnknownFields", "RoutePolicyValidator.collect"),
            pos(H, "How is the gateway notified over Kafka after a configuration change is committed?",
                    "GatewayConfigurationKafkaPublisher.publish", "ConsumerService.notifyGateway"),
            pos(T, "How are management actions recorded in the audit log?", "AuditService.record"),
            pos(H, "How does the management service stop route target URLs from pointing to private networks?",
                    "TargetUrlPolicy.check", "TargetUrlPolicy.isNonPublic", "RoutePolicyValidator.validateTarget"),
            pos(T, "How are gateway and admin account passwords synchronised from environment variables at startup?",
                    "AccountPasswordSync.afterSingletonsInstantiated", "AccountPasswordSync.sync"),

            // ---- general out-of-repository probes ---------------------------------------------------
            general(T, "How does the payment service refund a credit card charge?", "payment", "refund"),
            general(H, "Which machine learning model ranks product recommendations?", "recommendation", "machine"),
            general(T, "How are video files transcoded into multiple resolutions?", "video", "transcod"),
            general(H, "How are PDF invoices generated and emailed to customers?", "invoice", "pdf"),
            general(T, "How does the chess engine evaluate board positions?", "chess", "checkmate"),
            general(H, "Which recipe ingredients are stored for each meal plan?", "recipe", "ingredient"),
            general(T, "How are airline seats reserved during checkout?", "airline", "seat"),
            general(H, "How does the music player shuffle a playlist?", "playlist", "music"),
            general(T, "How are satellite images classified for crop health?", "satellite", "crop"),
            general(H, "How does the game engine detect physics collisions?", "collision", "physics"),
            general(T, "How are hospital patient appointments scheduled with doctors?", "patient", "hospital"),

            // ---- hard negatives: gateway features that need repository code ---------------------
            hard(T, "How does the gateway mirror live traffic to a shadow backend for testing?", "mirror", "shadow"),
            hard(H, "How does the gateway keep sticky sessions so a client always reaches the same backend?",
                    "sticky", "affinity", "jsessionid"),
            hard(T, "How does the gateway block requests by the client's country using GeoIP?",
                    "geoip", "maxmind", "geolocation", "country"),
            hard(H, "How does the gateway translate SOAP XML requests into JSON for REST backends?", "soap", "wsdl"),
            hard(T, "How does the gateway limit GraphQL query depth and complexity?", "graphql", "complexity"),
            hard(H, "How are webhook deliveries signed and retried to subscriber URLs?", "webhook", "subscriber"),
            hard(T, "How does the gateway challenge suspected bots with a CAPTCHA?", "captcha", "recaptcha"),
            hard(H, "How are API usage invoices calculated and billed to consumers each month?", "invoice", "billing"),
            hard(T, "How does the gateway verify AWS Signature Version 4 signed requests?", "sigv4", "aws"),
            hard(H, "How are blocked IP addresses learned from an external threat-intelligence reputation feed?",
                    "threat", "reputation", "intelligence"),
            hard(T, "How are request payloads encrypted with a customer-managed KMS key?", "kms", "encrypt"),

            // ---- hard negatives a dependency or configuration alone could provide ------------------
            hardDependency(H, "How does the gateway proxy gRPC calls to backend services?",
                    List.of("grpc", "protobuf"), List.of("grpc", "protobuf")),
            hardDependency(T, "How does the gateway proxy WebSocket upgrade requests?",
                    List.of("websocket"), List.of("websocket")),
            hardDependency(H, "How are traces exported to Zipkin or OpenTelemetry collectors?",
                    List.of("zipkin", "jaeger", "opentelemetry"), List.of("zipkin", "opentelemetry", "micrometer-tracing")),
            hardDependency(T, "How does the gateway discover backends through Eureka or Consul service discovery?",
                    List.of("eureka", "consul"), List.of("eureka", "consul")),
            hardDependency(H, "How do administrators sign in to the management console with SAML single sign-on?",
                    List.of("saml"), List.of("saml")),
            hardDependency(T, "How are gateway responses compressed with gzip or brotli?",
                    List.of("gzip", "brotli", "deflate"), List.of("brotli")));

    // ---- configuration ----------------------------------------------------------------------

    private static List<PropertySource<?>> applicationYml() {
        try {
            return new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static StandardEnvironment ymlEnvironment() {
        StandardEnvironment env = new StandardEnvironment();
        applicationYml().forEach(ps -> env.getPropertySources().addLast(ps));
        return env;
    }

    /** app.rag.* exactly as the application binds it. */
    static RagProperties ragProperties() {
        return Binder.get(ymlEnvironment()).bind("app.rag", RagProperties.class).get();
    }

    private static JdbcTemplate readOnlyJdbc() {
        return readOnlyJdbc(Gate.from(System::getProperty));
    }

    /**
     * Refuses (before any DataSource exists) without opt-in, an explicit URL, or a user name. Phase O3: DB_PASSWORD may
     * be left unset, and then the PostgreSQL driver reads the standard password file itself (pgpass.conf / .pgpass,
     * exactly as {@code psql -w} does), so a read-only role's password never has to pass through an environment variable.
     */
    static JdbcTemplate readOnlyJdbc(Gate gate) {
        String url = gate.requireJdbcUrl();
        Assumptions.assumeTrue(System.getenv("DB_USERNAME") != null,
                "DB_USERNAME is not set; the benchmark needs database credentials (DB_PASSWORD or a pgpass file).");
        CONNECTION_ATTEMPTS.incrementAndGet();
        DriverManagerDataSource ds = new DriverManagerDataSource(url);
        Properties p = new Properties();
        p.setProperty("user", System.getenv("DB_USERNAME"));
        if (System.getenv("DB_PASSWORD") != null) {
            p.setProperty("password", System.getenv("DB_PASSWORD"));
        }
        p.setProperty("options", "-c default_transaction_read_only=on");
        ds.setConnectionProperties(p);
        return new JdbcTemplate(ds);
    }

    /** Repository id, owner and indexed commit of the benchmark repository (aborts if absent). */
    private record Target(long repoId, long userId, String sha) {
    }

    private static Target target(JdbcTemplate jdbc) {
        Assumptions.assumeTrue(System.getenv("DB_USERNAME") != null && System.getenv("DB_PASSWORD") != null,
                "DB_USERNAME / DB_PASSWORD are not set; the benchmark needs the local database.");
        String repoName = System.getProperty("benchmark.repo", DEFAULT_REPO);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, user_id, last_indexed_sha FROM repos WHERE full_name = ? AND last_indexed_sha IS NOT NULL",
                repoName);
        Assumptions.assumeTrue(rows.size() == 1, "Repository " + repoName + " is not indexed in this database.");
        Map<String, Object> r = rows.get(0);
        return new Target(((Number) r.get("id")).longValue(), ((Number) r.get("user_id")).longValue(),
                (String) r.get("last_indexed_sha"));
    }

    // ---- dataset validation (no embeddings needed) ------------------------------------------------

    enum Validity { VALID, INVALID, EXCLUDED }

    private record Validation(Validity validity, String detail) {
    }

    /** Count of matches for one absence term on each signal: full-text, chunk text, symbol name or path. */
    private static int[] presence(JdbcTemplate jdbc, Target t, String term) {
        String base = " FROM code_chunks c JOIN repos r ON r.id = c.repo_id WHERE c.repo_id = ? AND r.user_id = ?";
        String like = "%" + term.toLowerCase(Locale.ROOT) + "%";
        return new int[]{
                jdbc.queryForObject("SELECT count(*)" + base + " AND c.search_tsv @@ to_tsquery('simple', ?)",
                        Integer.class, t.repoId(), t.userId(), term.toLowerCase(Locale.ROOT) + ":*"),
                jdbc.queryForObject("SELECT count(*)" + base + " AND lower(c.content) LIKE ?",
                        Integer.class, t.repoId(), t.userId(), like),
                jdbc.queryForObject("SELECT count(*)" + base
                                + " AND (lower(coalesce(c.symbol_name, '')) LIKE ? OR lower(c.file_path) LIKE ?)",
                        Integer.class, t.repoId(), t.userId(), like, like)};
    }

    /** Result of checking a source checkout against the index; null root = not supplied. */
    private record SourceCheck(boolean verified, String detail, Path root) {
    }

    private static String git(Path root, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", root.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return p.waitFor() == 0 ? out : null;
    }

    /** Exact indexed commit, clean tree, every indexed file present and every chunk found verbatim. */
    private static SourceCheck verifySourceRoot(JdbcTemplate jdbc, Target t) throws Exception {
        String configured = System.getProperty("benchmark.sourceRoot");
        if (configured == null || configured.isBlank()) {
            return new SourceCheck(false, "no -Dbenchmark.sourceRoot given", null);
        }
        Path root = Path.of(configured);
        String head = git(root, "rev-parse", "HEAD");
        if (head == null) {
            return new SourceCheck(false, "not a git working tree: " + root, root);
        }
        if (!head.equals(t.sha())) {
            return new SourceCheck(false, "HEAD " + head + " != indexed " + t.sha(), root);
        }
        String status = git(root, "status", "--porcelain");
        if (status == null || !status.isEmpty()) {
            return new SourceCheck(false, "working tree is not clean", root);
        }
        List<Map<String, Object>> chunks = jdbc.queryForList(
                "SELECT c.file_path, c.content FROM code_chunks c JOIN repos r ON r.id = c.repo_id"
                        + " WHERE c.repo_id = ? AND r.user_id = ?", t.repoId(), t.userId());
        Map<String, String> files = new LinkedHashMap<>();
        for (Map<String, Object> c : chunks) {
            String path = (String) c.get("file_path");
            String text = files.computeIfAbsent(path, p -> {
                try {
                    Path f = root.resolve(p);
                    return Files.exists(f) ? Files.readString(f).replace("\r\n", "\n") : null;
                } catch (IOException e) {
                    return null;
                }
            });
            if (text == null) {
                return new SourceCheck(false, "indexed file missing in checkout: " + path, root);
            }
            String content = ((String) c.get("content")).replace("\r\n", "\n");
            if (!text.contains(content.strip())) {
                return new SourceCheck(false, "chunk text not found verbatim in " + path, root);
            }
        }
        return new SourceCheck(true, "verified " + head + " (" + files.size() + " files, " + chunks.size() + " chunks)", root);
    }

    private static List<String> dependencyHits(Path root, List<String> patterns) throws IOException {
        List<String> hits = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path build : walk.filter(p -> {
                String n = p.getFileName().toString();
                return n.equals("pom.xml") || n.equals("build.gradle") || n.equals("build.gradle.kts");
            }).filter(p -> !p.toString().contains("/target/") && !p.toString().contains("\\target\\")).toList()) {
                String text = Files.readString(build).toLowerCase(Locale.ROOT);
                for (String pattern : patterns) {
                    if (text.contains(pattern.toLowerCase(Locale.ROOT))) {
                        hits.add(pattern + " in " + root.relativize(build));
                    }
                }
            }
        }
        return hits;
    }

    private static Map<Item, Validation> validate(JdbcTemplate jdbc, Target t, SourceCheck source,
                                                  StringBuilder report) throws Exception {
        Map<Item, Validation> out = new LinkedHashMap<>();
        for (Item item : BENCHMARK) {
            if (item.kind() == Kind.POSITIVE) {
                List<String> problems = new ArrayList<>();
                for (String sym : item.relevant()) {
                    Integer files = jdbc.queryForObject("SELECT count(DISTINCT c.file_path) FROM code_chunks c"
                                    + " JOIN repos r ON r.id = c.repo_id WHERE c.repo_id = ? AND r.user_id = ? AND c.symbol_name = ?",
                            Integer.class, t.repoId(), t.userId(), sym);
                    if (files == null || files != 1) {
                        problems.add(sym + " in " + files + " files");
                    }
                }
                out.put(item, problems.isEmpty() ? new Validation(Validity.VALID, "labels ok")
                        : new Validation(Validity.INVALID, "labels: " + problems));
                continue;
            }
            List<String> present = new ArrayList<>();
            for (String term : item.absenceTerms()) {
                int[] p = presence(jdbc, t, term);
                if (p[0] + p[1] + p[2] > 0) {
                    present.add(term + " fts=" + p[0] + " text=" + p[1] + " symbolOrPath=" + p[2]);
                }
            }
            if (item.absenceTerms().size() < 2 && !item.dependencyBased()) {
                out.put(item, new Validation(Validity.INVALID, "fewer than 2 absence terms"));
            } else if (!present.isEmpty()) {
                out.put(item, new Validation(Validity.INVALID, "present in index: " + present));
            } else if (item.dependencyBased()) {
                if (!source.verified()) {
                    out.put(item, new Validation(Validity.EXCLUDED, "dependency check not possible: " + source.detail()));
                } else {
                    List<String> hits = dependencyHits(source.root(), item.dependencyPatterns());
                    out.put(item, hits.isEmpty()
                            ? new Validation(Validity.VALID, "absent from index and build files")
                            : new Validation(Validity.INVALID, "declared dependency: " + hits));
                }
            } else {
                out.put(item, new Validation(Validity.VALID, "absent: " + item.absenceTerms()
                        + " on full-text, chunk text, symbol names and file paths"));
            }
        }
        report.append("source checkout: ").append(source.detail()).append('\n');
        out.forEach((item, v) -> {
            if (v.validity() != Validity.VALID) {
                report.append(String.format("  %s [%s %s] %s :: %s%n", v.validity(), item.kind(), item.split(),
                        v.detail(), item.question()));
            }
        });
        return out;
    }

    @Test
    void datasetIsValidAgainstTheIndex() throws Exception {
        JdbcTemplate jdbc = readOnlyJdbc();
        Target t = target(jdbc);
        StringBuilder report = new StringBuilder();
        Map<Item, Validation> v = validate(jdbc, t, verifySourceRoot(jdbc, t), report);
        System.out.println(report);

        long positives = BENCHMARK.stream().filter(i -> i.kind() == Kind.POSITIVE).count();
        long general = BENCHMARK.stream().filter(i -> i.kind() == Kind.GENERAL_NEGATIVE).count();
        long hardCode = BENCHMARK.stream().filter(i -> i.kind() == Kind.HARD_NEGATIVE && !i.dependencyBased()).count();
        assertThat(positives).isGreaterThanOrEqualTo(40);
        assertThat(general + hardCode).isGreaterThanOrEqualTo(20);
        assertThat(hardCode).isGreaterThanOrEqualTo(10);
        assertThat(BENCHMARK.stream().map(Item::question).distinct().count()).isEqualTo(BENCHMARK.size());
        assertThat(v.values()).as("no INVALID item (a label or an absence claim is wrong)")
                .noneMatch(x -> x.validity() == Validity.INVALID);
    }

    // ---- live gate regression (no embeddings needed) -------------------------------------------------

    @Test
    void notFoundGateAgainstTheLiveIndex() {
        JdbcTemplate jdbc = readOnlyJdbc();
        Target t = target(jdbc);
        HybridRetriever retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), ragProperties());
        double max = ragProperties().maxDistance();
        Function<Double, RetrievalResult> far = d -> new RetrievalResult(List.of(new ScoredChunk(
                new RetrievedChunk(1, "f", "s", "METHOD", 1, 2, "x", "sha"), 0.1, d, null)), 20, 20, d, 0);
        Function<String, NotFoundGate.Decision> at085 = q -> NotFoundGate.decide(far.apply(0.85), max,
                QueryTerms.of(q), () -> retriever.evidenceSource(t.userId(), t.repoId()));

        // The three original probes: no keyword evidence; not found above the threshold.
        for (String probe : List.of("How does the payment service refund a credit card charge?",
                "Which machine learning model ranks product recommendations?",
                "How are video files transcoded into multiple resolutions?")) {
            assertThat(at085.apply(probe)).as(probe)
                    .isEqualTo(new NotFoundGate.Decision(true, NotFoundGate.Reason.NO_STRONG_EVIDENCE));
        }
        // Legitimate in-repository questions survive a far vector distance through R3 / R4.
        assertThat(at085.apply("Where is IDEMPOTENCY_MISMATCH thrown?").reason()).isEqualTo(NotFoundGate.Reason.LITERAL);
        assertThat(at085.apply("Which code reads gateway.cache.max-body-bytes?").reason()).isEqualTo(NotFoundGate.Reason.LITERAL);
        assertThat(at085.apply("When does the circuit breaker open after consecutive failures?").reason())
                .isEqualTo(NotFoundGate.Reason.COVERAGE);
        assertThat(at085.apply("How does the bulkhead limit concurrent requests per route?").reason())
                .isEqualTo(NotFoundGate.Reason.COVERAGE);

        // Isolation: another user sees no chunks, so no evidence at all.
        NotFoundGate.EvidenceSource foreign = retriever.evidenceSource(t.userId() + 1_000_000L, t.repoId());
        assertThat(foreign.totalChunks()).isZero();
        assertThat(NotFoundGate.decide(far.apply(0.85), max, QueryTerms.of("Where is IDEMPOTENCY_MISMATCH thrown?"),
                () -> foreign).notFound()).isTrue();
    }

    // ---- fingerprint ----------------------------------------------------------------------------------

    /** Dataset, labels and split assignments, one line per item. */
    static String datasetDescription() {
        StringBuilder in = new StringBuilder();
        for (Item i : BENCHMARK) {
            in.append(i.split()).append('|').append(i.kind()).append('|').append(i.question())
                    .append('|').append(i.relevant()).append('|').append(i.absenceTerms()).append('|')
                    .append(i.dependencyPatterns()).append('\n');
        }
        return in.toString();
    }

    /** See {@link BenchmarkFingerprint}: gate, retrieval AND evaluation code, dataset, commit, config. */
    static String fingerprint(Target t) throws Exception {
        StandardEnvironment env = ymlEnvironment();
        return BenchmarkFingerprint.compute(
                BenchmarkFingerprint.readSources(),
                NotFoundGate.parametersDescription(),
                BenchmarkEvaluator.VERSION,
                datasetDescription(),
                t.sha(),
                env.getProperty("spring.ai.openai.embedding.model") + "/"
                        + env.getProperty("spring.ai.openai.embedding.dimensions"),
                ragProperties().toString());
    }

    // ---- embeddings cache -----------------------------------------------------------------------------

    /** Marker identifying files written by this benchmark; anything else is never overwritten. */
    static final String CACHE_FORMAT = "codesentinel-retrieval-benchmark-embeddings-v1";

    /** Embedding model settings exactly as the application binds them (cache is only valid for these). */
    private static String embeddingSettings() {
        StandardEnvironment env = ymlEnvironment();
        return env.getProperty("spring.ai.openai.embedding.model") + "/"
                + env.getProperty("spring.ai.openai.embedding.dimensions");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, float[]> loadOrCreateEmbeddings(Path cache, List<String> needed) throws IOException {
        Map<String, float[]> vectors = new LinkedHashMap<>();
        JsonMapper json = JsonMapper.builder().build();
        String settings = embeddingSettings();
        if (Files.exists(cache)) {
            Map<String, Object> stored;
            try {
                stored = json.readValue(cache.toFile(), Map.class);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Refusing to use or overwrite " + cache.toAbsolutePath()
                        + ": it is not a benchmark embeddings cache.", e);
            }
            if (!CACHE_FORMAT.equals(stored.get("format"))) {
                throw new IllegalStateException("Refusing to use or overwrite " + cache.toAbsolutePath()
                        + ": it is not a benchmark embeddings cache (format marker missing).");
            }
            if (settings.equals(stored.get("embedding"))) {
                ((Map<String, List<Number>>) stored.get("vectors")).forEach((q, v) -> {
                    float[] f = new float[v.size()];
                    for (int i = 0; i < f.length; i++) {
                        f[i] = v.get(i).floatValue();
                    }
                    vectors.put(q, f);
                });
            }
            // Different embedding model/dimensions: cached vectors are stale and ignored.
        }

        List<String> missing = needed.stream().filter(q -> !vectors.containsKey(q)).toList();
        if (missing.isEmpty()) {
            return vectors;
        }

        // refuses -Dbenchmark.embed=true without the separate paid authorization
        boolean allowed = Gate.from(System::getProperty).paidEmbeddingsAuthorized();
        String key = System.getenv("OPENAI_API_KEY");
        Assumptions.assumeTrue(allowed && key != null && !key.isBlank(),
                missing.size() + " question embeddings are not cached at " + cache.toAbsolutePath()
                        + ". Re-run with -Dbenchmark.embed=true, -D" + PAID_EMBEDDINGS + "=true and OPENAI_API_KEY"
                        + " set to compute them once (paid embeddings call). Retrieval quality was NOT measured.");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withInitializer(ctx -> applicationYml()
                        .forEach(ps -> ctx.getEnvironment().getPropertySources().addLast(ps)))
                .withPropertyValues("spring.ai.openai.api-key=" + key)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    EmbeddingModel model = ctx.getBean(EmbeddingModel.class);
                    for (String q : missing) {
                        vectors.put(q, model.embed(q));
                    }
                });

        // Only benchmark questions and their vectors are written: never the API key or config.
        Set<String> questions = new LinkedHashSet<>(BENCHMARK.stream().map(Item::question).toList());
        Map<String, List<Float>> out = new LinkedHashMap<>();
        vectors.forEach((q, v) -> {
            if (!questions.contains(q)) {
                return;     // drop vectors of questions no longer in the benchmark
            }
            List<Float> list = new ArrayList<>(v.length);
            for (float f : v) {
                list.add(f);
            }
            out.put(q, list);
        });
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("format", CACHE_FORMAT);
        file.put("embedding", settings);
        file.put("vectors", out);

        Path dir = cache.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "question-embeddings", ".tmp");
        try {
            json.writeValue(tmp.toFile(), file);
            Files.move(tmp, cache, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return vectors;
    }

    @Test
    void measureRetrievalAndGateOnTheSelectedSplit() throws Exception {

        JdbcTemplate jdbc = readOnlyJdbc();
        Target t = target(jdbc);
        Split split = Split.valueOf(System.getProperty("benchmark.split", "TUNE").toUpperCase(Locale.ROOT));
        String fp = fingerprint(t);
        System.out.println("benchmark split=" + split + " evaluator=" + BenchmarkEvaluator.VERSION + " fingerprint=" + fp);
        BenchmarkFingerprint.requireFrozen(split, System.getProperty("benchmark.frozenFingerprint"), fp);

        StringBuilder report = new StringBuilder();
        Map<Item, Validation> validity = validate(jdbc, t, verifySourceRoot(jdbc, t), report);
        assertThat(validity.values()).noneMatch(x -> x.validity() == Validity.INVALID);

        List<Item> items = BenchmarkEvaluator.forSplit(BENCHMARK, split);
        Map<String, float[]> vectors = loadOrCreateEmbeddings(
                Path.of(System.getProperty("benchmark.embeddings", DEFAULT_CACHE.toString())),
                BENCHMARK.stream().map(Item::question).toList());

        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setReadOnly(true);
        RagProperties props = ragProperties();
        HybridRetriever retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), props);

        BenchmarkEvaluator.Ranking hybrid = new BenchmarkEvaluator.Ranking("hybrid");
        BenchmarkEvaluator.Ranking vectorOnly = new BenchmarkEvaluator.Ranking("vector");
        BenchmarkEvaluator.Ranking keywordOnly = new BenchmarkEvaluator.Ranking("keyword");
        BenchmarkEvaluator.GateTally gates = new BenchmarkEvaluator.GateTally();
        List<String> excluded = new ArrayList<>();
        int foreignChunks = 0;
        List<String> lines = new ArrayList<>();

        for (Item item : items) {
            if (validity.get(item).validity() == Validity.EXCLUDED) {
                excluded.add(item.question() + " (" + validity.get(item).detail() + ")");
                continue;
            }
            float[] v = vectors.get(item.question());
            RetrievalResult rr = tx.execute(s -> retriever.retrieve(t.userId(), t.repoId(), item.question(), v));
            NotFoundGate.Decision gate = NotFoundGate.decide(rr, props.maxDistance(), QueryTerms.of(item.question()),
                    () -> retriever.evidenceSource(t.userId(), t.repoId()));

            List<Long> ids = rr.chunks().stream().map(sc -> sc.chunk().id()).toList();
            if (!ids.isEmpty()) {
                Integer own = jdbc.queryForObject("SELECT count(*) FROM code_chunks c JOIN repos r ON r.id = c.repo_id"
                        + " WHERE c.id = ANY(?) AND c.repo_id = ? AND r.user_id = ?", Integer.class,
                        ids.toArray(Long[]::new), t.repoId(), t.userId());
                foreignChunks += ids.size() - (own == null ? 0 : own);
            }

            if (item.kind() == Kind.POSITIVE) {
                hybrid.add(item.relevant(), rr.chunks().stream().map(sc -> sc.chunk().symbolName()).toList());
                vectorOnly.add(item.relevant(), tx.execute(s -> retriever.vectorOnly(t.userId(), t.repoId(), v))
                        .stream().map(sc -> sc.chunk().symbolName()).toList());
                keywordOnly.add(item.relevant(), tx.execute(s -> retriever.keywordOnly(t.userId(), t.repoId(), item.question()))
                        .stream().map(sc -> sc.chunk().symbolName()).toList());
                gates.positive(item.question(), gate, rr.bestDistance());
                lines.add(String.format(Locale.ROOT, "  [pos] gate=%s best=%.3f :: %s", gate.reason(), rr.bestDistance(), item.question()));
            } else {
                gates.negative(item.kind(), item.question(), gate, rr.bestDistance());
                lines.add(String.format(Locale.ROOT, "  [%s] gate=%s best=%.3f :: %s",
                        item.kind() == Kind.HARD_NEGATIVE ? "hard" : "gen", gate.reason(), rr.bestDistance(), item.question()));
            }
        }

        // Cross-user isolation: another user id retrieves nothing and has no evidence.
        long otherUser = t.userId() + 1_000_000L;
        Item first = BENCHMARK.get(0);
        RetrievalResult foreign = tx.execute(s -> retriever.retrieve(otherUser, t.repoId(), first.question(),
                vectors.get(first.question())));

        report.append(String.format(Locale.ROOT, "%nRetrieval benchmark split=%s fingerprint=%s%n", split, fp));
        report.append(String.format(Locale.ROOT, "repo commit=%s config=%s%n", t.sha(), props));
        report.append(String.format(Locale.ROOT, "evaluator=%s positives=%d negatives=%s excluded=%d%n",
                BenchmarkEvaluator.VERSION, gates.positives, gates.negatives, excluded.size()));
        report.append("Ranking on positives (top-6 lists; MRR@6 = mean reciprocal rank within the top 6):\n");
        report.append(hybrid.line()).append('\n').append(vectorOnly.line()).append('\n').append(keywordOnly.line()).append('\n');
        gates.appendTo(report);
        report.append(String.format(Locale.ROOT, "chunks outside the authorized repo/user: %d; other-user query returned %d chunks%n",
                foreignChunks, foreign.chunks().size()));
        excluded.forEach(e -> report.append("  EXCLUDED ").append(e).append('\n'));
        lines.forEach(l -> report.append(l).append('\n'));
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/retrieval-benchmark-report-" + split.name().toLowerCase(Locale.ROOT) + ".txt"),
                report.toString());

        // Only invariants are asserted; quality numbers are reported, never judged against invented targets.
        assertThat(foreignChunks).isZero();
        assertThat(foreign.chunks()).isEmpty();
    }

    // ---- Milestone 2: channel snapshot for offline fusion experiments ---------------------------------

    /** Opt-in (in addition to {@link #OPT_IN}): writes {@link #SNAPSHOT} for {@code FusionBenchmarkIT}. */
    static final String EXPORT_CHANNELS = "benchmark.exportChannels";
    static final Path SNAPSHOT = Path.of("target/retrieval-benchmark/channel-snapshot.json");
    static final String SNAPSHOT_FORMAT = "codesentinel-fusion-channel-snapshot-v1";

    /**
     * Records, for every benchmark question of BOTH splits, the three channel lists exactly as the production SQL
     * returns them (read-only, cached embeddings only), the fused list of the code at export time and the gate
     * decision. Only metadata is written: path, symbol, chunk type, line range, channel score, identifier and match
     * rank. No chunk content, no database ids, no vectors. Fusion strategies are then replayed offline on these lists
     * with the production {@link CandidateFusion}, so tuning needs no database, no embeddings and no paid call.
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = EXPORT_CHANNELS, matches = "true")
    void exportChannelSnapshotForOfflineFusion() throws Exception {
        JdbcTemplate jdbc = readOnlyJdbc();
        Target t = target(jdbc);
        Map<Item, Validation> validity = validate(jdbc, t, verifySourceRoot(jdbc, t), new StringBuilder());
        Map<String, float[]> vectors = loadOrCreateEmbeddings(
                Path.of(System.getProperty("benchmark.embeddings", DEFAULT_CACHE.toString())),
                BENCHMARK.stream().map(Item::question).toList());
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setReadOnly(true);
        RagProperties props = ragProperties();
        HybridRetriever retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), props);

        List<Map<String, Object>> items = new ArrayList<>();
        java.util.Set<Long> allIds = new java.util.HashSet<>();
        for (Item item : BENCHMARK) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("question", item.question());
            m.put("split", item.split().name());
            m.put("kind", item.kind().name());
            m.put("relevant", new ArrayList<>(item.relevant()));
            Validation v = validity.get(item);
            m.put("excluded", v.validity() == Validity.EXCLUDED);
            if (v.validity() != Validity.EXCLUDED) {
                float[] q = vectors.get(item.question());
                CandidateFusion.Channels ch = tx.execute(s -> retriever.channels(t.userId(), t.repoId(), item.question(), q));
                RetrievalResult fused = tx.execute(s -> retriever.retrieve(t.userId(), t.repoId(), item.question(), q));
                NotFoundGate.Decision gate = NotFoundGate.decide(fused, props.maxDistance(), QueryTerms.of(item.question()),
                        () -> retriever.evidenceSource(t.userId(), t.repoId()));
                m.put("vector", ch.vector().stream().map(h -> chunkJson(h.chunk(), h.score(), null, null)).toList());
                m.put("keyword", ch.keyword().stream().map(h -> chunkJson(h.chunk(), h.score(), null, null)).toList());
                m.put("identifier", ch.identifier().stream()
                        .map(h -> chunkJson(h.chunk(), null, h.ident(), h.matchRank())).toList());
                m.put("productionFused", fused.chunks().stream().map(c -> chunkKey(c.chunk())).toList());
                m.put("gateReason", gate.reason() == null ? null : gate.reason().name());
                m.put("gateNotFound", gate.notFound());
                ch.vector().forEach(h -> allIds.add(h.chunk().id()));
                ch.keyword().forEach(h -> allIds.add(h.chunk().id()));
                ch.identifier().forEach(h -> allIds.add(h.chunk().id()));
            }
            items.add(m);
        }
        Integer own = allIds.isEmpty() ? 0 : jdbc.queryForObject("SELECT count(*) FROM code_chunks c JOIN repos r"
                + " ON r.id = c.repo_id WHERE c.id = ANY(?) AND c.repo_id = ? AND r.user_id = ?", Integer.class,
                allIds.toArray(Long[]::new), t.repoId(), t.userId());
        assertThat(own).as("every exported chunk belongs to the benchmark repository and owner").isEqualTo(allIds.size());

        Map<String, Object> file = new LinkedHashMap<>();
        file.put("format", SNAPSHOT_FORMAT);
        file.put("fingerprint", fingerprint(t));
        file.put("commit", t.sha());
        file.put("config", props.toString());
        file.put("exportFusion", props.fusion().toString());
        file.put("items", items);
        Files.createDirectories(SNAPSHOT.toAbsolutePath().getParent());
        JsonMapper.builder().build().writeValue(SNAPSHOT.toFile(), file);
        System.out.println("channel snapshot written: " + SNAPSHOT.toAbsolutePath() + " items=" + items.size()
                + " chunks=" + allIds.size());
    }

    private static Map<String, Object> chunkJson(RetrievedChunk c, Double score, String ident, Integer matchRank) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", chunkKey(c));
        m.put("path", c.filePath());
        m.put("symbol", c.symbolName());
        m.put("type", c.chunkType());
        m.put("start", c.startLine());
        m.put("end", c.endLine());
        if (score != null) {
            m.put("score", score);
        }
        if (ident != null) {
            m.put("ident", ident);
            m.put("matchRank", matchRank);
        }
        return m;
    }

    /** Identity of a chunk without its database id. */
    static String chunkKey(RetrievedChunk c) {
        return c.filePath() + ":" + c.startLine() + "-" + c.endLine() + ":" + c.chunkType() + ":" + c.symbolName();
    }
}

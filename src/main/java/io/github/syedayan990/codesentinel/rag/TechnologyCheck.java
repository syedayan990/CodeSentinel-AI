package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.guard.OutputGuard;
import io.github.syedayan990.codesentinel.optimize.SymbolIndexTool;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers "does this project use X?" without a model call when the index holds no trace of X. Any mention of X or
 * one of its package names, anywhere in the indexed code, configuration, docs or build files, sends the question
 * down the normal path instead, so a "yes" is always a grounded, cited model answer. The deterministic answer says
 * what X is, that it was not found in what was indexed, and which dependencies the project declares.
 */
@Component
public class TechnologyCheck {

    static final int MAX_DEPENDENCIES_SHOWN = 15;
    static final int MAX_PROJECT_WINDOWS = 20;

    /** A technology the check can describe, with the names it goes by in code and build files. */
    record Technology(String name, String definition, List<String> aliases) {

        List<String> searchTerms() {
            List<String> terms = new ArrayList<>();
            terms.add(name);
            terms.addAll(aliases);
            return terms;
        }
    }

    /** What a usage question asks about: a known technology, or only the word as asked. */
    public record Asked(String name, Technology known, boolean hinglish) {
    }

    public record Answer(String text, List<Citation> citations) {
    }

    private static Technology tech(String name, String definition, String... aliases) {
        return new Technology(name, definition, List.of(aliases));
    }

    static final List<Technology> GLOSSARY = List.of(
            tech("Kafka", "a distributed event-streaming platform for publishing and consuming messages between "
                    + "services.", "kafka-python", "confluent-kafka", "kafkajs", "sarama", "spring-kafka"),
            tech("RabbitMQ", "a message broker that routes messages from producers to consumers through queues.",
                    "amqp", "pika", "amqplib", "spring-rabbit"),
            tech("Celery", "a Python task queue for running work in background workers."),
            tech("Redis", "an in-memory key-value store, often used as a cache, message broker or session store.",
                    "ioredis", "redis-py", "jedis", "lettuce", "go-redis"),
            tech("PostgreSQL", "an open-source relational database.",
                    "postgres", "psycopg", "psycopg2", "\"pg\"", "'pg'", "pgx", "asyncpg"),
            tech("MySQL", "an open-source relational database.",
                    "mysql2", "pymysql", "mysqlclient", "mysql-connector"),
            tech("SQLite", "a small relational database kept in a single file inside the application.",
                    "sqlite3", "better-sqlite3"),
            tech("MongoDB", "a document database that stores JSON-like records.",
                    "mongo", "pymongo", "mongoose", "mongo-driver", "spring-data-mongodb"),
            tech("Elasticsearch", "a search and analytics engine for full-text search over indexed documents.",
                    "elasticsearch-py", "@elastic/elasticsearch", "opensearch"),
            tech("gRPC", "a remote procedure call framework that sends Protocol Buffers over HTTP/2.",
                    "grpcio", "@grpc/grpc-js", "protobuf"),
            tech("GraphQL", "a query language for APIs in which the client asks for exactly the fields it needs.",
                    "graphene", "apollo", "graphql-java"),
            tech("WebSocket", "a protocol for a long-lived, two-way connection between a client and a server.",
                    "websockets", "\"ws\"", "socket.io"),
            tech("Docker", "a tool for packaging and running applications in containers.",
                    "dockerfile", "docker-compose"),
            tech("Kubernetes", "a system for deploying, scaling and managing containers across machines.",
                    "k8s", "kubectl", "helm"),
            tech("Terraform", "a tool for describing and provisioning infrastructure as code.",
                    "hashicorp", "tfvars"),
            tech("Nginx", "a web server often used as a reverse proxy and load balancer."),
            tech("AWS SDK", "the libraries for calling Amazon Web Services from code.",
                    "boto3", "botocore", "aws-sdk", "@aws-sdk", "aws-sdk-go"),
            tech("Firebase", "a hosted platform of backend services such as authentication, databases and hosting.",
                    "firebase-admin"),
            tech("Stripe", "a payments platform with an API for charging cards and managing subscriptions."),
            tech("OpenAI", "an API for hosted language and embedding models.", "spring-ai-openai"),
            tech("LangChain", "a framework for building applications around language models.", "langchain4j"),
            tech("Axios", "a promise-based HTTP client for JavaScript."),
            tech("React", "a JavaScript library for building user interfaces from components.", "react-dom"),
            tech("Vue", "a JavaScript framework for building user interfaces.", "vue-router", "nuxt"),
            tech("Angular", "a TypeScript framework for building web applications.", "@angular/core"),
            tech("Next.js", "a React framework for server-rendered and static web applications.",
                    "nextjs", "\"next\"", "next.config", "next/router"),
            tech("Webpack", "a bundler that packages JavaScript modules and assets for the browser."),
            tech("Vite", "a build tool and development server for web frontends."),
            tech("Django", "a Python web framework with an object-relational mapper, templates and an admin site."),
            tech("Flask", "a lightweight Python web framework."),
            tech("FastAPI", "a Python framework for building APIs from type-annotated functions."),
            tech("Express", "a minimal web framework for Node.js.", "expressjs"),
            tech("Spring Boot", "a Java framework for building stand-alone Spring applications.",
                    "spring-boot", "spring-boot-starter", "springboot"),
            tech("Hibernate", "a Java object-relational mapper and the usual JPA implementation.",
                    "hibernate-core", "jpa"),
            tech("JUnit", "a unit-testing framework for Java.", "junit-jupiter"),
            tech("pytest", "a testing framework for Python."),
            tech("Jest", "a testing framework for JavaScript and TypeScript.", "ts-jest"),
            tech("JWT", "JSON Web Tokens, a compact signed format for passing claims such as a user's identity.",
                    "jsonwebtoken", "pyjwt", "jjwt", "golang-jwt"),
            tech("OAuth", "an authorization protocol that lets an application act for a user without their "
                    + "password.", "oauth2", "authlib", "passport"),
            tech("Prometheus", "a monitoring system that scrapes metrics over HTTP and stores them as time series.",
                    "prometheus_client", "micrometer-registry-prometheus"));

    private static final Map<String, Technology> BY_KEY = new HashMap<>();

    static {
        for (Technology t : GLOSSARY) {
            for (String term : t.searchTerms()) {
                BY_KEY.putIfAbsent(key(term), t);
            }
        }
    }

    /** "Next.js", "nextjs" and "next js" are one technology; so are "Spring Boot" and "springboot". */
    private static String key(String term) {
        return term.toLowerCase(Locale.ROOT).replaceAll("[\\s._\"'-]", "");
    }

    private static final String SUBJECT =
            "(?:it|we|you|this|the|(?:this|the)\\s+(?:project|repo|repository|app|application|codebase|code)"
                    + "|[\\w.-]+)";
    private static final String PLACE =
            "(?:\\s+(?:here|anywhere|at all|in (?:this|the) (?:project|repo|repository|app|codebase|code)))?";

    private static final List<Pattern> ENGLISH = List.of(
            Pattern.compile("^(?:does|do|did)\\s+" + SUBJECT
                    + "\\s+(?:use|depend on|rely on|connect to|talk to)\\s+(?<x>.+?)" + PLACE + "$"),
            Pattern.compile("^is\\s+(?<x>.+?)\\s+(?:being\\s+)?used" + PLACE + "$"));

    private static final List<Pattern> HINGLISH = List.of(
            Pattern.compile("^kya\\s+(?:isme|ismein|is\\s+(?:project|repo|repository|app|code)\\s+(?:me|mein|mai))"
                    + "\\s+(?<x>.+?)\\s+use\\s+(?:hua|hota|kiya|ho raha)\\s+(?:hai|he|h)$"),
            Pattern.compile("^(?:(?:isme|ismein|is\\s+(?:project|repo|code)\\s+(?:me|mein))\\s+)?(?<x>.+?)"
                    + "\\s+use\\s+(?:hua|hota|kiya)\\s+(?:hai|he|h)\\s+kya$"));

    private static final Pattern EDGE = Pattern.compile("^[\\s\"'`]+|[\\s\"'`?.!]+$");
    private static final Pattern ARTICLE = Pattern.compile("^(?:the|a|an|any)\\s+");
    /** "the Redis client" asks about Redis: a trailing kind word does not belong to the name. */
    private static final Pattern KIND_WORD = Pattern.compile(
            "\\s+(?:library|framework|database|db|sdk|package|client|driver|server|module)$");
    private static final Pattern ONE_NAME = Pattern.compile("[a-z0-9][a-z0-9._+-]{0,29}");

    /** Ideas rather than products: "does it use caching?" is not answered from a word search. */
    private static final Set<String> CONCEPTS = Set.of(
            "authentication", "authorization", "auth", "caching", "cache", "logging", "logs", "tests", "testing",
            "database", "databases", "db", "queue", "queues", "threads", "threading", "async", "asynchronous",
            "encryption", "hashing", "validation", "pagination", "retries", "retry", "timeouts", "timeout",
            "compression", "sessions", "cookies", "proxies", "proxy", "ssl", "tls", "https", "http", "json",
            "xml", "yaml", "sql", "orm", "mvc", "rest", "apis", "microservices", "containers", "typescript",
            "javascript", "python", "java", "go", "golang", "recursion", "inheritance", "generics", "lambdas",
            "streams", "events", "callbacks", "promises", "middleware", "plugins", "hooks", "decorators");

    /** A usage question about one technology, or empty for every other question. */
    public static Optional<Asked> asked(String question) {
        if (question == null || question.length() > 160) {
            return Optional.empty();
        }
        String q = EDGE.matcher(question.strip().replaceAll("\\s+", " ")).replaceAll("");
        String lower = q.toLowerCase(Locale.ROOT);
        boolean hinglish = false;
        String x = match(ENGLISH, lower, q);
        if (x == null) {
            x = match(HINGLISH, lower, q);
            hinglish = x != null;
        }
        if (x == null) {
            return Optional.empty();
        }
        hinglish = hinglish || QuestionIntent.isHinglish(question);
        x = KIND_WORD.matcher(ARTICLE.matcher(x).replaceFirst("")).replaceFirst("");
        Technology known = BY_KEY.get(key(x));
        if (known != null) {
            return Optional.of(new Asked(known.name(), known, hinglish));
        }
        String word = x.toLowerCase(Locale.ROOT);
        if (!ONE_NAME.matcher(word).matches() || CONCEPTS.contains(word) || QueryTerms.isStopOrGeneric(word)) {
            return Optional.empty();
        }
        return Optional.of(new Asked(x, null, hinglish));
    }

    private static String match(List<Pattern> patterns, String lower, String original) {
        for (Pattern p : patterns) {
            Matcher m = p.matcher(lower);
            if (m.matches()) {
                return original.substring(m.start("x"), m.end("x")).strip();
            }
        }
        return null;
    }

    /**
     * The first indexed file mentioning any term, and how many files are indexed. Whole-word, case-insensitive, over
     * content, path and symbol name of every chunk. Same repository and owner filters as retrieval.
     */
    static final String EVIDENCE_SQL = """
            SELECT (SELECT c.file_path
                    FROM code_chunks c
                    WHERE c.repo_id = r.id
                      AND (c.content ~* ANY(?::text[])
                           OR c.file_path ~* ANY(?::text[])
                           OR coalesce(c.symbol_name, '') ~* ANY(?::text[]))
                    LIMIT 1) AS hit,
                   (SELECT count(DISTINCT c.file_path) FROM code_chunks c WHERE c.repo_id = r.id) AS files
            FROM repos r
            WHERE r.id = ? AND r.user_id = ?
            """;

    /** The line windows of the shallowest project and build files. */
    static final String PROJECT_FILES_SQL = """
            SELECT c.file_path, c.start_line, c.end_line, c.content
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND c.chunk_type = 'CONFIG'
              AND lower(regexp_replace(c.file_path, '^.*/', '')) IN ('pom.xml', 'build.gradle', 'build.gradle.kts',
                  'package.json', 'pyproject.toml', 'requirements.txt', 'setup.cfg', 'go.mod')
            ORDER BY length(c.file_path) - length(replace(c.file_path, '/', '')), c.file_path, c.start_line
            LIMIT ?
            """;

    record Evidence(String hit, long files) {
    }

    record ProjectFile(String path, int startLine, int endLine, String text) {
    }

    private final JdbcTemplate jdbc;

    public TechnologyCheck(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The deterministic answer when nothing mentions the technology, or empty to take the normal path. */
    public Optional<Answer> answer(long userId, Repo repo, Asked asked) {
        if (repo == null || repo.getId() == null || repo.getLastIndexedSha() == null || asked == null) {
            return Optional.empty();
        }
        List<String> patterns = asked.known() == null ? List.of(wholeWord(asked.name()))
                : asked.known().searchTerms().stream().map(TechnologyCheck::wholeWord).toList();
        Evidence evidence = jdbc.query(EVIDENCE_SQL, ps -> {
            for (int i = 1; i <= 3; i++) {
                ps.setArray(i, ps.getConnection().createArrayOf("text", patterns.toArray()));
            }
            ps.setLong(4, repo.getId());
            ps.setLong(5, userId);
        }, rs -> rs.next() ? new Evidence(rs.getString("hit"), rs.getLong("files")) : null);
        if (evidence == null || evidence.hit() != null || evidence.files() == 0) {
            return Optional.empty();
        }
        List<ProjectFile> projectFiles = projectFiles(userId, repo.getId());
        List<String> dependencies = new ArrayList<>(new LinkedHashSet<>(projectFiles.stream()
                .flatMap(f -> dependencies(f.path(), f.text()).stream()).toList()));
        List<Citation> citations = new ArrayList<>();
        for (ProjectFile f : projectFiles) {
            citations.add(Citation.of(citations.size() + 1, repo.getFullName(), repo.getLastIndexedSha(), f.path(),
                    f.startLine(), f.endLine(), null));
        }
        String text = text(asked, evidence.files(), projectFiles, dependencies);
        // Dependency names and paths come from the repository: text the output guard would change is not sent
        return OutputGuard.needsSanitizing(text) ? Optional.empty() : Optional.of(new Answer(text, citations));
    }

    /** Each file's windows joined back into its text, for the files at the shallowest depth found. */
    private List<ProjectFile> projectFiles(long userId, long repoId) {
        Map<String, TreeMap<Integer, String>> lines = new LinkedHashMap<>();
        jdbc.query(PROJECT_FILES_SQL, rs -> {
            TreeMap<Integer, String> file = lines.computeIfAbsent(rs.getString("file_path"), p -> new TreeMap<>());
            String[] content = String.valueOf(rs.getString("content")).split("\\R", -1);
            int start = rs.getInt("start_line");
            for (int i = 0; i < content.length; i++) {
                file.putIfAbsent(start + i, content[i]);
            }
        }, repoId, userId, MAX_PROJECT_WINDOWS);
        int depth = lines.keySet().stream().mapToInt(TechnologyCheck::depth).min().orElse(0);
        List<ProjectFile> out = new ArrayList<>();
        lines.forEach((path, byLine) -> {
            if (depth(path) == depth) {
                out.add(new ProjectFile(path, byLine.firstKey(), byLine.lastKey(), String.join("\n", byLine.values())));
            }
        });
        return out;
    }

    private static int depth(String path) {
        return (int) path.chars().filter(c -> c == '/').count();
    }

    /** A case-insensitive whole-term pattern; terms may hold . - / @ and quotes, so \m and \M would not fit. */
    static String wholeWord(String term) {
        return "(^|[^[:alnum:]_])" + term.toLowerCase(Locale.ROOT).replaceAll("([.+*?()\\[\\]{}|^$\\\\])", "\\\\$1")
                + "([^[:alnum:]_]|$)";
    }

    static String text(Asked asked, long files, List<ProjectFile> projectFiles, List<String> dependencies) {
        boolean hi = asked.hinglish();
        StringBuilder sb = new StringBuilder();
        if (asked.known() != null) {
            sb.append("**").append(asked.name()).append("**: ").append(asked.known().definition()).append("\n\n");
        }
        sb.append(hi
                ? "Yeh repository " + asked.name() + " use karta hua nahi dikhta: indexed code, configuration aur "
                        + "build files mein iska koi zikr nahi mila (" + files + " files dekhi gayi)."
                : "This repository doesn't appear to use " + asked.name() + ": it isn't mentioned in the indexed "
                        + "code, configuration or build files (" + files + " files searched).");
        sb.append("\n\n");
        if (projectFiles.isEmpty()) {
            sb.append(hi ? "Koi project ya build file indexed nahi hai, isliye declared dependencies nahi dikha sakte."
                    : "No project or build file is indexed, so its declared dependencies can't be listed.");
            return sb.toString();
        }
        List<String> sources = new ArrayList<>();
        for (int i = 0; i < projectFiles.size(); i++) {
            sources.add(SymbolIndexTool.codeSpan(projectFiles.get(i).path()) + " [" + (i + 1) + "]");
        }
        String from = String.join(hi ? " aur " : " and ", sources);
        if (dependencies.isEmpty()) {
            return sb.append(hi ? "Project files (" + from + ") mein koi declared dependency nahi mili."
                    : "Its project files (" + from + ") declare no dependencies.").toString();
        }
        sb.append(hi ? "Iski declared dependencies (" + from + " se): " : "Its declared dependencies (from " + from
                + "): ");
        List<String> shown = dependencies.stream().limit(MAX_DEPENDENCIES_SHOWN).map(SymbolIndexTool::codeSpan)
                .toList();
        sb.append(String.join(", ", shown));
        int more = dependencies.size() - shown.size();
        if (more > 0) {
            sb.append(hi ? ", aur " + more + " aur" : ", and " + more + " more");
        }
        return sb.append('.').toString();
    }

    private static final Pattern MAVEN_DEPENDENCY = Pattern.compile("(?s)<dependency>(.*?)</dependency>");
    private static final Pattern MAVEN_ARTIFACT = Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");
    private static final Pattern GRADLE = Pattern.compile("(?m)^\\s*(?:implementation|api|compile|compileOnly"
            + "|runtimeOnly|testImplementation|testRuntimeOnly|annotationProcessor|kapt)\\s*\\(?\\s*['\"]"
            + "[^'\":\\s]+:([^'\":\\s]+)(?::[^'\"]*)?['\"]");
    private static final Pattern PACKAGE_SECTION = Pattern.compile("\"(?:dependencies|devDependencies)\"\\s*:\\s*\\{");
    private static final Pattern JSON_KEY = Pattern.compile("\"([^\"]+)\"\\s*:");
    private static final Pattern PYPROJECT_LIST = Pattern.compile("(?m)^\\s*dependencies\\s*=\\s*\\[");
    /** The name at the start of each quoted item; a quoted version inside an environment marker is not one. */
    private static final Pattern QUOTED_REQUIREMENT =
            Pattern.compile("(?:^|,)\\s*[\"']\\s*([A-Za-z0-9][A-Za-z0-9._-]*)");
    private static final Pattern REQUIREMENT = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9._-]*)");
    private static final Pattern TOML_TABLE = Pattern.compile("^\\s*\\[([^\\]]+)]");
    private static final Pattern TOML_KEY = Pattern.compile("^\\s*([A-Za-z0-9][A-Za-z0-9._-]*)\\s*=");
    private static final Pattern GO_REQUIRE_ONE = Pattern.compile("(?m)^\\s*require\\s+([^\\s(]+)\\s+v");
    private static final Pattern GO_REQUIRE_BLOCK = Pattern.compile("(?s)require\\s*\\((.*?)\\)");
    private static final Pattern GO_MODULE_LINE = Pattern.compile("(?m)^\\s*([^\\s/][^\\s]*)\\s+v");

    /** The dependency names a project or build file declares, in order; small tolerant readers, no parsers. */
    static List<String> dependencies(String path, String text) {
        if (path == null || text == null) {
            return List.of();
        }
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        switch (name) {
            case "pom.xml" -> {
                Matcher d = MAVEN_DEPENDENCY.matcher(text);
                while (d.find()) {
                    Matcher a = MAVEN_ARTIFACT.matcher(d.group(1));
                    if (a.find()) {
                        out.add(a.group(1));
                    }
                }
            }
            case "build.gradle", "build.gradle.kts" -> all(GRADLE.matcher(text), out);
            case "package.json" -> {
                Matcher section = PACKAGE_SECTION.matcher(text);
                while (section.find()) {
                    int end = text.indexOf('}', section.end());
                    all(JSON_KEY.matcher(text.substring(section.end(), end < 0 ? text.length() : end)), out);
                }
            }
            case "pyproject.toml" -> pyproject(text, out);
            case "requirements.txt" -> {
                for (String line : text.split("\\R")) {
                    requirement(line, out);
                }
            }
            case "setup.cfg" -> setupCfg(text, out);
            case "go.mod" -> {
                all(GO_REQUIRE_ONE.matcher(text), out);
                Matcher block = GO_REQUIRE_BLOCK.matcher(text);
                while (block.find()) {
                    all(GO_MODULE_LINE.matcher(block.group(1)), out);
                }
            }
            default -> {
            }
        }
        return new ArrayList<>(new LinkedHashSet<>(out));
    }

    private static void all(Matcher m, List<String> out) {
        while (m.find()) {
            out.add(m.group(1));
        }
    }

    private static void requirement(String line, List<String> out) {
        String s = line.replaceAll("#.*", "").strip();
        if (s.isEmpty() || s.startsWith("-")) {
            return;
        }
        Matcher m = REQUIREMENT.matcher(s);
        if (m.find()) {
            out.add(m.group(1));
        }
    }

    private static void pyproject(String text, List<String> out) {
        String code = text.replaceAll("(?m)^\\s*#.*$", "");
        Matcher list = PYPROJECT_LIST.matcher(code);
        if (list.find()) {
            all(QUOTED_REQUIREMENT.matcher(code.substring(list.end(), listEnd(code, list.end()))), out);
        }
        boolean poetry = false;
        for (String line : text.split("\\R")) {
            Matcher table = TOML_TABLE.matcher(line);
            if (table.find()) {
                poetry = table.group(1).strip().equals("tool.poetry.dependencies");
                continue;
            }
            Matcher key = poetry ? TOML_KEY.matcher(line) : null;
            if (key != null && key.find() && !key.group(1).equals("python")) {
                out.add(key.group(1));
            }
        }
    }

    /** The closing bracket of a TOML array, outside quotes: {@code "requests[socks]>=2"} holds one of its own. */
    private static int listEnd(String text, int from) {
        char quote = 0;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == ']') {
                return i;
            }
        }
        return text.length();
    }

    private static void setupCfg(String text, List<String> out) {
        boolean inRequires = false;
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("install_requires")) {
                inRequires = true;
                int eq = trimmed.indexOf('=');
                requirement(eq < 0 ? "" : trimmed.substring(eq + 1), out);
                continue;
            }
            if (inRequires && !line.isEmpty() && Character.isWhitespace(line.charAt(0))) {
                requirement(trimmed, out);
            } else if (!trimmed.isEmpty()) {
                inRequires = false;
            }
        }
    }
}

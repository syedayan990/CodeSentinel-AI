package io.github.syedayan990.codesentinel.agent.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentGuards;
import io.github.syedayan990.codesentinel.agent.ToolInputException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Read-only GitHub client for PR review. Only GET requests exist here; there is no method that creates,
 * edits, comments on or merges anything.
 *
 * <p>Tokens come from {@link GitHubTokenSource#withToken} and are used only for the Authorization header of
 * the one request in that callback; no returned record contains a token. Nothing is logged. Every failure is
 * reduced to a {@link GitHubPrException} with a stable code (no response bodies or headers).
 *
 * <p>URIs are built from validated parts with per-segment encoding and no template expansion, so a path
 * containing '{', '/', '?' or '#' cannot change the request.
 */
@Component
public class GitHubPrClient {

    /** Largest file read before {@code FILE_TOO_LARGE}. */
    public static final int MAX_FILE_BYTES = 1_000_000;
    static final int FILES_PER_PAGE = 100;
    /** GitHub lists at most 3000 files for a PR. */
    static final int MAX_FILE_PAGES = 30;
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");
    private static final MediaType DIFF = MediaType.parseMediaType("application/vnd.github.diff");
    private static final MediaType RAW = MediaType.parseMediaType("application/vnd.github.raw+json");

    private final RestClient http;
    private final GitHubTokenSource tokens;
    private final String baseUrl;

    @Autowired
    public GitHubPrClient(GitHubTokenSource tokens, @Value("${app.github.api-url}") String baseUrl) {
        this(tokens, baseUrl, RestClient.builder().requestFactory(timeouts()));
    }

    /** For tests: a builder bound to a mock server. */
    GitHubPrClient(GitHubTokenSource tokens, String baseUrl, RestClient.Builder builder) {
        this.tokens = tokens;
        this.baseUrl = baseUrl;
        this.http = builder
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader(HttpHeaders.USER_AGENT, "codesentinel")
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {
                    throw new GitHubPrException(map(res.getStatusCode(), res.getHeaders()));
                })
                .build();
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(5));
        f.setReadTimeout(Duration.ofSeconds(15));
        return f;
    }

    // ------------------------------------------------------------------ records

    /** A PR snapshot. Reviews bind to {@code headSha} and {@code baseSha}. */
    public record PullRequest(int number, String state, String headSha, String baseSha, String baseRef,
                              Integer changedFiles) {
    }

    public record ChangedFile(String filename, String status) {
    }

    /**
     * @param files        at most {@code maxFiles} unique names, in GitHub's order
     * @param complete     the whole list was retrieved and matches the PR's reported file count
     * @param exceedsLimit the PR changes more than {@code maxFiles} files (the review cannot be complete)
     */
    public record ChangedFiles(List<ChangedFile> files, boolean complete, boolean exceedsLimit) {
        public ChangedFiles {
            files = List.copyOf(files);
        }
    }

    public record DiffText(String text, boolean truncated) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PullDto(Integer number, String state, RefDto head, RefDto base,
                   @JsonProperty("changed_files") Integer changedFiles) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record RefDto(String sha, String ref) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record FileDto(String filename, String status) {
    }

    // ------------------------------------------------------------------ operations

    public PullRequest getPullRequest(long userId, String fullName, int number) {
        URI uri = uri(fullName, "pulls", String.valueOf(positive(number)));
        PullDto dto = call(() -> tokens.withRepoToken(userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.PULL_REQUEST_READ, token -> http.get().uri(uri)
                .headers(h -> h.setBearerAuth(token)).retrieve().body(PullDto.class)));
        if (dto == null || dto.number() == null || dto.number() != number || dto.head() == null || dto.base() == null
                || !validSha(dto.head().sha()) || !validSha(dto.base().sha())) {
            throw new GitHubPrException(AgentErrorCode.TOOL_FAILED);
        }
        return new PullRequest(number, dto.state(), dto.head().sha(), dto.base().sha(), dto.base().ref(),
                dto.changedFiles());
    }

    /**
     * Pages through the PR's files until the end of the list or until {@code maxFiles + 1} unique names were
     * seen (enough to know the PR is over the limit). Never reports a truncated list as complete.
     */
    public ChangedFiles listChangedFiles(long userId, String fullName, PullRequest pr, int maxFiles) {
        if (maxFiles < 1) {
            throw new IllegalArgumentException("maxFiles must be positive");
        }
        int pages = Math.min(MAX_FILE_PAGES, (maxFiles + FILES_PER_PAGE) / FILES_PER_PAGE);
        Map<String, ChangedFile> unique = new LinkedHashMap<>();
        boolean endReached = false;
        for (int page = 1; page <= pages && unique.size() <= maxFiles; page++) {
            URI uri = UriComponentsBuilder.fromUri(uri(fullName, "pulls", String.valueOf(positive(pr.number())), "files"))
                    .queryParam("per_page", FILES_PER_PAGE).queryParam("page", page).build(true).toUri();
            List<FileDto> batch = call(() -> tokens.withRepoToken(userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.PULL_REQUEST_READ, token -> http.get().uri(uri)
                    .headers(h -> h.setBearerAuth(token)).retrieve()
                    .body(new ParameterizedTypeReference<List<FileDto>>() {
                    })));
            List<FileDto> items = batch == null ? List.of() : batch;
            for (FileDto f : items) {
                if (f == null || f.filename() == null || f.filename().isBlank()) {
                    throw new GitHubPrException(AgentErrorCode.TOOL_FAILED);
                }
                unique.putIfAbsent(f.filename(), new ChangedFile(f.filename(), f.status()));
                if (unique.size() > maxFiles) {
                    break;
                }
            }
            if (items.size() < FILES_PER_PAGE) {
                endReached = true;
                break;
            }
        }
        boolean exceeds = unique.size() > maxFiles;
        List<ChangedFile> kept = new ArrayList<>(unique.values());
        if (exceeds) {
            kept = kept.subList(0, maxFiles);
        }
        boolean complete = endReached && !exceeds
                && (pr.changedFiles() == null || pr.changedFiles() == unique.size());
        return new ChangedFiles(kept, complete, exceeds);
    }

    /** The PR's unified diff, at most {@code maxChars} characters (read lazily; larger diffs are not buffered). */
    public DiffText getDiff(long userId, String fullName, int number, int maxChars) {
        if (maxChars < 1) {
            throw new IllegalArgumentException("maxChars must be positive");
        }
        URI uri = uri(fullName, "pulls", String.valueOf(positive(number)));
        return call(() -> tokens.withRepoToken(userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.PULL_REQUEST_READ, token -> http.get().uri(uri)
                .headers(h -> {
                    h.setBearerAuth(token);
                    h.setAccept(List.of(DIFF));
                })
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw new GitHubPrException(map(res.getStatusCode(), res.getHeaders()));
                    }
                    return readChars(res.getBody(), maxChars);
                })));
    }

    /**
     * A file's text at an exact commit (never a branch name). Fails with NOT_FOUND (missing file or a
     * directory), FILE_TOO_LARGE (over {@value #MAX_FILE_BYTES} bytes) or BINARY_FILE.
     */
    public String getFileAtCommit(long userId, String fullName, String path, String commitSha) {
        String safe = AgentGuards.safePath(path);
        if (!validSha(commitSha)) {
            throw new ToolInputException(AgentErrorCode.TOOL_FAILED);
        }
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(baseUrl)
                .pathSegment("repos", owner(fullName), repo(fullName), "contents");
        for (String segment : safe.split("/")) {
            b.pathSegment(segment);
        }
        URI uri = b.queryParam("ref", commitSha).build().encode().toUri();
        byte[] bytes = call(() -> tokens.withRepoToken(userId, fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose.PULL_REQUEST_READ, token -> http.get().uri(uri)
                .headers(h -> {
                    h.setBearerAuth(token);
                    h.setAccept(List.of(RAW));
                })
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw new GitHubPrException(map(res.getStatusCode(), res.getHeaders()));
                    }
                    MediaType type = res.getHeaders().getContentType();
                    if (type != null && MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)) {
                        throw new GitHubPrException(AgentErrorCode.NOT_FOUND);   // a directory listing, not a file
                    }
                    return readBytes(res.getBody(), MAX_FILE_BYTES);
                })));
        for (byte value : bytes) {
            if (value == 0) {
                throw new GitHubPrException(AgentErrorCode.BINARY_FILE);
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Re-reads the PR and fails with PR_CHANGED_DURING_REVIEW when its head or base moved. Used around
     * reads that GitHub cannot pin to a commit (the diff and the file list).
     */
    public PullRequest assertSnapshot(long userId, String fullName, int number, String headSha, String baseSha) {
        PullRequest now = getPullRequest(userId, fullName, number);
        if (!now.headSha().equals(headSha) || !now.baseSha().equals(baseSha)) {
            throw new GitHubPrException(AgentErrorCode.PR_CHANGED_DURING_REVIEW);
        }
        return now;
    }

    // ------------------------------------------------------------------ helpers

    static boolean validSha(String sha) {
        return sha != null && SHA.matcher(sha).matches();
    }

    private static int positive(int number) {
        if (number < 1) {
            throw new ToolInputException(AgentErrorCode.WRONG_PR);
        }
        return number;
    }

    private URI uri(String fullName, String... tail) {
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(baseUrl)
                .pathSegment("repos", owner(fullName), repo(fullName));
        for (String t : tail) {
            b.pathSegment(t);
        }
        return b.build().encode().toUri();
    }

    private static String owner(String fullName) {
        String safe = AgentGuards.safeRepoFullName(fullName);
        return safe.substring(0, safe.indexOf('/'));
    }

    private static String repo(String fullName) {
        String safe = AgentGuards.safeRepoFullName(fullName);
        return safe.substring(safe.indexOf('/') + 1);
    }

    private static <T> T call(Supplier<T> request) {
        try {
            return request.get();
        } catch (GitHubPrException | ToolInputException e) {
            throw e;
        } catch (ResourceAccessException e) {
            throw new GitHubPrException(AgentErrorCode.GITHUB_UNAVAILABLE);
        } catch (RestClientException e) {
            // includes a GitHubPrException thrown by a status handler and wrapped by the client
            Throwable cause = e.getCause();
            if (cause instanceof GitHubPrException g) {
                throw g;
            }
            throw new GitHubPrException(AgentErrorCode.TOOL_FAILED);
        } catch (RuntimeException e) {
            throw new GitHubPrException(AgentErrorCode.TOOL_FAILED);
        }
    }

    /** Status code (and rate-limit headers) to a stable code. Bodies are never read. */
    static AgentErrorCode map(HttpStatusCode status, HttpHeaders headers) {
        int code = status.value();
        boolean rateLimited = "0".equals(headers.getFirst("X-RateLimit-Remaining"))
                || headers.getFirst("Retry-After") != null;
        if (code == 429 || (code == 403 && rateLimited)) {
            return AgentErrorCode.GITHUB_RATE_LIMITED;
        }
        if (code == 401 || code == 403) {
            return AgentErrorCode.GITHUB_ACCESS_DENIED;
        }
        if (code == 404) {
            return AgentErrorCode.NOT_FOUND;
        }
        if (status.is5xxServerError()) {
            return AgentErrorCode.GITHUB_UNAVAILABLE;
        }
        return AgentErrorCode.TOOL_FAILED;
    }

    private static DiffText readChars(InputStream body, int maxChars) throws IOException {
        try (Reader r = new InputStreamReader(body, StandardCharsets.UTF_8)) {
            char[] buf = new char[Math.min(maxChars + 1, 64 * 1024)];
            StringBuilder out = new StringBuilder();
            int n;
            while (out.length() <= maxChars && (n = r.read(buf, 0, Math.min(buf.length, maxChars + 1 - out.length()))) > 0) {
                out.append(buf, 0, n);
            }
            boolean truncated = out.length() > maxChars;
            if (truncated) {
                int end = maxChars;
                if (Character.isHighSurrogate(out.charAt(end - 1))) {
                    end--;
                }
                out.setLength(end);
            }
            return new DiffText(out.toString(), truncated);
        }
    }

    private static byte[] readBytes(InputStream body, int maxBytes) throws IOException {
        try (InputStream in = body) {
            byte[] bytes = in.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                throw new GitHubPrException(AgentErrorCode.FILE_TOO_LARGE);
            }
            return bytes;
        }
    }
}

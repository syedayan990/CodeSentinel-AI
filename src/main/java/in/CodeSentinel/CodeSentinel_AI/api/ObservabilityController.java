package in.CodeSentinel.CodeSentinel_AI.api;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Phase L1: {@code GET /api/me/observability?days=7} (1..30, default 7; otherwise 400 {@code INVALID_DAYS}).
 *
 * <p>The signed-in user's OWN activity over the last {@code days} UTC calendar days (today included), from data that
 * already exists: index jobs (with the V12 reuse / embedding counters), agent runs, approvals and their executions,
 * plus today's budgets and quotas (the same values as {@code GET /api/me/usage}). Numbers, dates and enum keys only:
 * never a question, prompt, goal, code excerpt, answer, repository name or token. Global metrics (traffic, latency,
 * answer routes, MCP, errors, cost) stay in Prometheus / Grafana and are not exposed here.
 */
@RestController
@RequestMapping("/api/me")
public class ObservabilityController {

    static final int MAX_DAYS = 30;
    static final String DAY_ZONE = "UTC";

    public record Indexing(long jobs, long done, long failed, long active, long chunksReused, long chunksEmbedded,
                           long embeddingTokens, long skippedFiles, long skippedBinary,
                           List<ObservabilityQueries.IndexDay> perDay) {
    }

    public record AgentRuns(long total, Map<String, Long> byStatus, Map<String, Long> byKind, long tokens,
                            List<ObservabilityQueries.RunDay> perDay) {
    }

    public record Approvals(Map<String, Long> byStatus, Map<String, Long> executions) {
    }

    public record Observability(int days, String dayZone, LocalDate from, LocalDate to, Map<String, Long> repos,
                                Indexing indexing, AgentRuns agentRuns, Approvals approvals,
                                UsageController.Usage today) {
    }

    private final ObservabilityQueries queries;
    private final UsageController usage;
    private final Clock clock;

    @Autowired
    public ObservabilityController(ObservabilityQueries queries, UsageController usage) {
        this(queries, usage, Clock.systemUTC());
    }

    public ObservabilityController(ObservabilityQueries queries, UsageController usage, Clock clock) {
        this.queries = queries;
        this.usage = usage;
        this.clock = clock;
    }

    @GetMapping("/observability")
    public Observability observability(@AuthenticationPrincipal Jwt jwt,
                                       @RequestParam(defaultValue = "7") int days) {
        if (days < 1 || days > MAX_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DAYS", "days must be between 1 and " + MAX_DAYS + ".");
        }
        long userId = Long.parseLong(jwt.getSubject());
        LocalDate to = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate from = to.minusDays(days - 1L);
        Instant since = from.atStartOfDay(ZoneOffset.UTC).toInstant();

        Map<String, Long> repos = new TreeMap<>();
        queries.repos(userId).forEach(r -> repos.put(r.status(), r.count()));

        ObservabilityQueries.IndexTotals t = queries.indexTotals(userId, since);
        Indexing indexing = new Indexing(t.jobs(), t.done(), t.failed(), t.active(), t.chunksReused(),
                t.chunksEmbedded(), t.embeddingTokens(), t.skippedFiles(), t.skippedBinary(),
                fillIndexDays(queries.indexDays(userId, since), from, to));

        Map<String, Long> byStatus = new TreeMap<>();
        Map<String, Long> byKind = new TreeMap<>();
        long total = 0;
        long tokens = 0;
        for (ObservabilityQueries.StatusCount r : queries.runs(userId, since)) {
            byStatus.merge(r.status(), r.count(), Long::sum);
            byKind.merge(r.kind(), r.count(), Long::sum);
            total += r.count();
            tokens += r.tokens();
        }
        AgentRuns runs = new AgentRuns(total, byStatus, byKind, tokens, fillRunDays(queries.runDays(userId, since), from, to));

        Map<String, Long> approvalStatus = new TreeMap<>();
        queries.approvals(userId, since).forEach(r -> approvalStatus.put(r.status(), r.count()));
        Map<String, Long> executions = new TreeMap<>();
        queries.executions(userId, since).forEach(r -> executions.put(r.status(), r.count()));

        return new Observability(days, DAY_ZONE, from, to, repos, indexing, runs,
                new Approvals(approvalStatus, executions), usage.usage(jwt));
    }

    /** One entry per UTC day from {@code from} to {@code to}; days without jobs are zero. */
    static List<ObservabilityQueries.IndexDay> fillIndexDays(List<ObservabilityQueries.IndexDay> rows, LocalDate from,
                                                             LocalDate to) {
        Map<LocalDate, ObservabilityQueries.IndexDay> byDay = new TreeMap<>();
        rows.forEach(r -> byDay.put(r.day(), r));
        List<ObservabilityQueries.IndexDay> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            out.add(byDay.getOrDefault(d, new ObservabilityQueries.IndexDay(d, 0, 0, 0, 0)));
        }
        return out;
    }

    static List<ObservabilityQueries.RunDay> fillRunDays(List<ObservabilityQueries.RunDay> rows, LocalDate from,
                                                         LocalDate to) {
        Map<LocalDate, ObservabilityQueries.RunDay> byDay = new TreeMap<>();
        rows.forEach(r -> byDay.put(r.day(), r));
        List<ObservabilityQueries.RunDay> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            out.add(byDay.getOrDefault(d, new ObservabilityQueries.RunDay(d, 0, 0)));
        }
        return out;
    }
}

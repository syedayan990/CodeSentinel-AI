package io.github.syedayan990.codesentinel.api;

import io.github.syedayan990.codesentinel.budget.BudgetProperties;
import io.github.syedayan990.codesentinel.budget.DailyTokenLedger;
import io.github.syedayan990.codesentinel.budget.RedisDailyTokenLedger;
import io.github.syedayan990.codesentinel.indexing.IndexRateLimiter;
import io.github.syedayan990.codesentinel.indexing.IndexingBudget;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * {@code GET /api/me/usage}: today's chat and indexing token budgets and the remaining request quotas of
 * the signed-in user. Numbers only, read-only (no counter is incremented). A value that cannot be read right now
 * (Redis unavailable, budget switched off) is {@code null}.
 */
@RestController
@RequestMapping("/api/me")
public class UsageController {

    /** One daily budget. */
    public record Budget(Long used, long limit, Instant resetsAt) {
    }

    /** One request quota. */
    public record Quota(long limit, long remaining, long resetsInSeconds) {
        static Quota of(ChatRateLimiter.Quota q) {
            return new Quota(q.limit(), q.remaining(), q.resetsInSeconds());
        }
    }

    public record Usage(Budget chat, Budget indexing, Quota chatRequests, Quota indexRequests) {
    }

    private final DailyTokenLedger chatLedger;
    private final BudgetProperties budget;
    private final IndexingBudget indexingBudget;
    private final ChatRateLimiter chatLimiter;
    private final IndexRateLimiter indexLimiter;
    private final Clock clock;

    @Autowired
    public UsageController(DailyTokenLedger chatLedger, BudgetProperties budget, IndexingBudget indexingBudget,
                           ChatRateLimiter chatLimiter, IndexRateLimiter indexLimiter) {
        this(chatLedger, budget, indexingBudget, chatLimiter, indexLimiter, Clock.systemUTC());
    }

    public UsageController(DailyTokenLedger chatLedger, BudgetProperties budget, IndexingBudget indexingBudget,
                           ChatRateLimiter chatLimiter, IndexRateLimiter indexLimiter, Clock clock) {
        this.chatLedger = chatLedger;
        this.budget = budget;
        this.indexingBudget = indexingBudget;
        this.chatLimiter = chatLimiter;
        this.indexLimiter = indexLimiter;
        this.clock = clock;
    }

    @GetMapping("/usage")
    public Usage usage(@AuthenticationPrincipal Jwt jwt) {
        long userId = Long.parseLong(jwt.getSubject());
        Instant midnight = LocalDate.now(clock.withZone(ZoneOffset.UTC)).plusDays(1).atStartOfDay(ZoneOffset.UTC)
                .toInstant();
        return new Usage(
                new Budget(chatUsed(userId), budget.dailyTokensPerUser(), midnight),
                new Budget(indexingBudget.usedToday(userId), indexingBudget.limit(), midnight),
                Quota.of(chatLimiter.quota(userId)),
                Quota.of(indexLimiter.quota(userId)));
    }

    private Long chatUsed(long userId) {
        if (!(chatLedger instanceof RedisDailyTokenLedger redis)) {
            return null;
        }
        try {
            return redis.usedToday(userId);
        } catch (RuntimeException e) {
            return null;
        }
    }
}

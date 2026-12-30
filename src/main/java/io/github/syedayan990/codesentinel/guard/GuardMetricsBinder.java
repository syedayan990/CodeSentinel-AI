package io.github.syedayan990.codesentinel.guard;

import io.github.syedayan990.codesentinel.observability.CodeSentinelMetrics;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Connects the static {@link InputGuard} to the metrics registry, so every blocked user text is counted by
 * detection layer and surface ({@code codesentinel.guard.blocked}). Tags only; the guard never passes the text.
 * Without the application (unit tests) the guard counts nothing.
 */
@Component
class GuardMetricsBinder implements DisposableBean {

    GuardMetricsBinder(CodeSentinelMetrics metrics) {
        InputGuard.listener(metrics::guardBlocked);
    }

    @Override
    public void destroy() {
        InputGuard.listener(null);
    }
}

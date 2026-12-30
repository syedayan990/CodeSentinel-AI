package io.github.syedayan990.codesentinel.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Agent worker settings ({@code app.agent.worker.*}); registered by {@code @ConfigurationPropertiesScan}.
 * Unset values use the defaults; explicit invalid values fail startup.
 *
 * <ul>
 *   <li>{@code threads}: runs executed concurrently by this instance;</li>
 *   <li>{@code queueCapacity}: runs waiting for a thread; beyond it a new run fails with AGENT_BUSY;</li>
 *   <li>{@code leaseDuration}: ownership lease; another instance may recover a run only after it expires;</li>
 *   <li>{@code renewInterval}: how often the owner renews (at most a third of the lease, so two renewals
 *       can fail before the lease runs out);</li>
 *   <li>{@code recoveryInterval}: how often expired leases and stranded QUEUED runs are looked for;</li>
 *   <li>{@code orphanAfter}: a QUEUED run this old may be claimed by any instance (its original instance
 *       may have died before starting it);</li>
 *   <li>{@code queueTimeout}: a QUEUED run this old that nobody claimed fails with QUEUE_TIMEOUT;</li>
 *   <li>{@code shutdownWait}: how long shutdown waits for running reviews to stop.</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "app.agent.worker")
public record AgentWorkerProperties(
        Integer threads,
        Integer queueCapacity,
        Duration leaseDuration,
        Duration renewInterval,
        Duration recoveryInterval,
        Duration orphanAfter,
        Duration queueTimeout,
        Duration shutdownWait
) {

    private static final String P = "app.agent.worker.";

    public AgentWorkerProperties {
        threads = threads == null ? 2 : threads;
        queueCapacity = queueCapacity == null ? 8 : queueCapacity;
        leaseDuration = leaseDuration == null ? Duration.ofMinutes(3) : leaseDuration;
        renewInterval = renewInterval == null ? Duration.ofSeconds(30) : renewInterval;
        recoveryInterval = recoveryInterval == null ? Duration.ofMinutes(1) : recoveryInterval;
        orphanAfter = orphanAfter == null ? Duration.ofMinutes(5) : orphanAfter;
        queueTimeout = queueTimeout == null ? Duration.ofMinutes(30) : queueTimeout;
        shutdownWait = shutdownWait == null ? Duration.ofSeconds(20) : shutdownWait;

        if (threads < 1 || threads > 32) {
            throw new IllegalArgumentException(P + "threads must be between 1 and 32.");
        }
        if (queueCapacity < 0 || queueCapacity > 1000) {
            throw new IllegalArgumentException(P + "queue-capacity must be between 0 and 1000.");
        }
        positive("lease-duration", leaseDuration);
        positive("renew-interval", renewInterval);
        positive("recovery-interval", recoveryInterval);
        positive("orphan-after", orphanAfter);
        positive("queue-timeout", queueTimeout);
        if (shutdownWait.isNegative()) {
            throw new IllegalArgumentException(P + "shutdown-wait must not be negative.");
        }
        if (renewInterval.multipliedBy(3).compareTo(leaseDuration) > 0) {
            throw new IllegalArgumentException(P + "renew-interval must be at most a third of lease-duration.");
        }
        if (queueTimeout.compareTo(orphanAfter) <= 0) {
            throw new IllegalArgumentException(P + "queue-timeout must be longer than orphan-after.");
        }
    }

    public static AgentWorkerProperties defaults() {
        return new AgentWorkerProperties(null, null, null, null, null, null, null, null);
    }

    private static void positive(String name, Duration d) {
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(P + name + " must be positive.");
        }
    }
}

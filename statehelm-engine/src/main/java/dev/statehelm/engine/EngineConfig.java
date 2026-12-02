package dev.statehelm.engine;

import java.time.Duration;
import java.util.UUID;

/**
 * Tunables for one engine replica.
 *
 * @param workerId unique id written to {@code step_jobs.worker_id} when this replica claims a step
 * @param batchSize maximum steps claimed per poll
 * @param maxConcurrentSteps cap on steps running at the same time on this replica
 * @param lease how long a claimed step stays leased before the reaper may return it to PENDING
 * @param pollInterval sleep between polls when no step is due
 * @param defaultTaskTimeout task timeout when the state has no {@code TimeoutSeconds}
 * @param reaperInterval how often the lease reaper runs
 */
public record EngineConfig(
        String workerId,
        int batchSize,
        int maxConcurrentSteps,
        Duration lease,
        Duration pollInterval,
        Duration defaultTaskTimeout,
        Duration reaperInterval) {

    /** Sensible defaults with a random worker id. */
    public static EngineConfig defaults() {
        return new EngineConfig(
                "worker-" + UUID.randomUUID(),
                20,
                200,
                Duration.ofSeconds(30),
                Duration.ofMillis(200),
                Duration.ofSeconds(60),
                Duration.ofSeconds(10));
    }

    /** Copy with a different lease duration. */
    public EngineConfig withLease(Duration newLease) {
        return new EngineConfig(workerId, batchSize, maxConcurrentSteps, newLease, pollInterval, defaultTaskTimeout, reaperInterval);
    }

    /** Copy with a different worker id. */
    public EngineConfig withWorkerId(String id) {
        return new EngineConfig(id, batchSize, maxConcurrentSteps, lease, pollInterval, defaultTaskTimeout, reaperInterval);
    }
}

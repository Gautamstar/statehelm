package dev.statehelm.app;

import dev.statehelm.engine.EngineListener;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;

/**
 * Publishes what this replica's engine does: {@code statehelm_step_duration_seconds} and
 * {@code statehelm_leases_expired_total}. Tags are limited to the state type and the outcome, both
 * small fixed sets, so the number of series does not grow with workflows or executions.
 */
final class EngineMetrics implements EngineListener {

    private static final Duration[] BUCKETS = {
        Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
        Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
        Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(30),
        Duration.ofSeconds(60)
    };

    private final MeterRegistry registry;
    private final Counter leasesExpired;

    EngineMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.leasesExpired = Counter.builder("statehelm.leases.expired")
                .description("Expired step leases this replica's reaper returned to PENDING")
                .register(registry);
    }

    @Override
    public void stepFinished(String stateType, StepOutcome outcome, Duration duration) {
        Timer.builder("statehelm.step.duration")
                .description("Time to run one claimed step, from loading it to committing its transition")
                .tag("state_type", stateType)
                .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                .serviceLevelObjectives(BUCKETS)
                .register(registry)
                .record(duration);
    }

    @Override
    public void leasesExpired(int count) {
        leasesExpired.increment(count);
    }
}

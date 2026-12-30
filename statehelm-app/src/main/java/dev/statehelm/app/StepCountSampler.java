package dev.statehelm.app;

import dev.statehelm.engine.ExecutionEngine.StepCounts;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes {@code statehelm_steps_pending} and {@code statehelm_steps_in_flight}. One background
 * thread counts the rows on a schedule and a scrape only reads the last sample, so a scrape never
 * waits for Postgres or for a pooled connection.
 *
 * <p>When sampling stops working the gauges keep the last value for {@link #STALE_AFTER_INTERVALS}
 * intervals and then report NaN. Age decides this instead of the failure itself, because a sample
 * can hang on a connection for a long time before it fails.
 */
final class StepCountSampler implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(StepCountSampler.class);
    static final int STALE_AFTER_INTERVALS = 3;

    private record Sample(StepCounts counts, long takenAt) {}

    private final Supplier<StepCounts> source;
    private final Duration interval;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("statehelm-step-count-sampler").unstarted(r));
    private volatile Sample last;
    private boolean failing;

    StepCountSampler(Supplier<StepCounts> source, Duration interval, MeterRegistry registry) {
        if (!interval.isPositive()) {
            throw new IllegalArgumentException("statehelm.metrics.sample-interval-seconds must be positive");
        }
        this.source = source;
        this.interval = interval;
        Gauge.builder("statehelm.steps.pending", this, s -> s.value(StepCounts::pendingDue))
                .description("Steps due now and not claimed, across all replicas (aggregate with max)")
                .register(registry);
        Gauge.builder("statehelm.steps.in.flight", this, s -> s.value(StepCounts::inFlight))
                .description("Steps claimed under a lease, across all replicas (aggregate with max)")
                .register(registry);
    }

    void start() {
        scheduler.scheduleWithFixedDelay(this::sample, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void sample() {
        try {
            StepCounts counts = source.get();
            last = new Sample(counts, System.nanoTime());
            failing = false;
        } catch (RuntimeException e) {
            if (!failing && !scheduler.isShutdown()) {
                LOG.warn("Cannot count step jobs; the step gauges turn to NaN until this works again", e);
            }
            failing = true;
        }
    }

    private double value(ToLongFunction<StepCounts> field) {
        Sample s = last;
        boolean fresh = s != null
                && System.nanoTime() - s.takenAt() <= interval.multipliedBy(STALE_AFTER_INTERVALS).toNanos();
        return fresh ? field.applyAsLong(s.counts()) : Double.NaN;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}

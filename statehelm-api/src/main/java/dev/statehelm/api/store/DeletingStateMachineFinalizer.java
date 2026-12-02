package dev.statehelm.api.store;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically purges {@code DELETING} state machines that no longer have any {@code RUNNING} executions.
 */
public final class DeletingStateMachineFinalizer implements AutoCloseable {

    public static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(30);

    private static final Logger LOG = LoggerFactory.getLogger(DeletingStateMachineFinalizer.class);

    private final StateMachineStore store;
    private final Duration interval;
    private ScheduledExecutorService scheduler;

    public DeletingStateMachineFinalizer(StateMachineStore store) {
        this(store, DEFAULT_INTERVAL);
    }

    public DeletingStateMachineFinalizer(StateMachineStore store, Duration interval) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.interval = Objects.requireNonNull(interval, "interval must not be null");
        if (interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("interval must be positive");
        }
    }

    /** Runs a single purge pass and returns the number of state machines purged. */
    public int purgeOnce() {
        return store.purgeDeleting();
    }

    /** Starts periodic purging on a daemon thread. */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                r -> Thread.ofPlatform().daemon().name("statehelm-sm-finalizer").unstarted(r));
        long millis = interval.toMillis();
        scheduler.scheduleWithFixedDelay(this::safePurge, millis, millis, TimeUnit.MILLISECONDS);
    }

    private void safePurge() {
        try {
            int purged = purgeOnce();
            if (purged > 0) {
                LOG.debug("Purged {} DELETING state machine(s)", purged);
            }
        } catch (RuntimeException e) {
            LOG.warn("DELETING state machine finalizer pass failed", e);
        }
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }
}

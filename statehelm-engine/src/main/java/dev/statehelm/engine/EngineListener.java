package dev.statehelm.engine;

import java.time.Duration;

/**
 * Receives engine measurements, so the application can publish metrics without the engine depending
 * on a metrics library. Calls arrive on worker threads after the database work is done; an
 * implementation must be fast and thread-safe. Exceptions it throws are logged and ignored.
 */
public interface EngineListener {

    /** Ignores everything. */
    EngineListener NONE = new EngineListener() {};

    /**
     * How one run of a claimed step ended. A step may run several times: a {@code Wait} state is
     * {@link #DEFERRED} on its first run and {@link #SUCCEEDED} on its second.
     */
    enum StepOutcome {
        /** The state completed and the execution (or its branch) advanced or ended. */
        SUCCEEDED,
        /** The state failed and a Catch rule moved the execution to its handler. */
        CAUGHT,
        /** The state failed and a Retry rule scheduled another run. */
        RETRIED,
        /** The state is parked: a Wait timer, a task token, or the branches of a Parallel or Map. */
        DEFERRED,
        /** The state failed with no Retry or Catch left. */
        FAILED,
        /** Another worker took the step over, so the result was dropped. */
        STALE,
        /** An unexpected error (for example a lost database connection); the lease reaper will retry the step. */
        ERROR
    }

    /** One claimed step ran, from loading it to committing its transition. */
    default void stepFinished(String stateType, StepOutcome outcome, Duration duration) {}

    /** The reaper on this replica returned {@code count} expired leases to PENDING. */
    default void leasesExpired(int count) {}
}

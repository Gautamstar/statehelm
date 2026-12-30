package dev.statehelm.engine;

import dev.statehelm.engine.EngineListener.StepOutcome;
import dev.statehelm.engine.StepClaimRepository.ClaimedStep;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The worker loop: claims due steps with {@code SKIP LOCKED}, runs each on its own virtual thread,
 * and applies the resulting transition. A step whose worker dies stays IN_FLIGHT until the
 * {@link LeaseReaper} returns it to PENDING, so processing is at-least-once and every step must be
 * safe to run again.
 */
public final class StepRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(StepRunner.class);

    private final StepClaimRepository claims;
    private final StepRepository steps;
    private final StateExecutor executor;
    private final TransitionService transitions;
    private final EngineConfig config;
    private final EngineListener listener;
    private final ExecutorService virtualThreads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits;
    private volatile boolean running;
    private volatile boolean abandoned;
    private Thread loop;

    StepRunner(StepClaimRepository claims, StepRepository steps, StateExecutor executor,
            TransitionService transitions, EngineConfig config, EngineListener listener) {
        this.claims = claims;
        this.steps = steps;
        this.executor = executor;
        this.transitions = transitions;
        this.config = config;
        this.listener = listener;
        this.permits = new Semaphore(config.maxConcurrentSteps());
    }

    /** Starts the polling loop on a daemon thread. */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        loop = Thread.ofPlatform().daemon().name("statehelm-step-runner").start(this::pollLoop);
    }

    /** Stops the polling loop; steps already running finish. */
    public synchronized void stop() {
        running = false;
        if (loop != null) {
            loop.interrupt();
        }
    }

    /**
     * Stops claiming and waits up to {@code timeout} for the steps already claimed to finish and
     * commit. Steps still running after that are abandoned, see {@link #close()}.
     *
     * @return true when every claimed step finished in time
     */
    public boolean drain(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        stop();
        boolean drained = false;
        try {
            // The loop goes first: until it exits it may still hand over a batch it has just claimed.
            if (awaitLoopExit(deadline)) {
                int all = config.maxConcurrentSteps();
                drained = permits.tryAcquire(all, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (drained) {
                    permits.release(all);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!drained) {
            abandoned = true;
            LOG.warn("{} step(s) did not finish within the {} s drain; they will run again after their leases expire",
                    config.maxConcurrentSteps() - permits.availablePermits(), timeout.toSeconds());
        }
        return drained;
    }

    private boolean awaitLoopExit(long deadline) throws InterruptedException {
        Thread current;
        synchronized (this) {
            current = loop;
        }
        return current == null || current.join(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
    }

    /**
     * Stops the loop without waiting and abandons steps that are still running: their results are no
     * longer applied and the rows stay IN_FLIGHT until the lease expires. The threads are not
     * interrupted, and results are dropped, because the resources a task uses are about to be closed
     * and an error caused by that must not be recorded as a failure of the workflow.
     */
    @Override
    public void close() {
        stop();
        abandoned = true;
        virtualThreads.shutdown();
    }

    /** Claims one batch, runs it to completion and returns how many steps were processed. */
    public int runOnce() {
        List<Future<?>> futures = dispatch(config.batchSize());
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                LOG.warn("Step failed", e);
            }
        }
        return futures.size();
    }

    private void pollLoop() {
        while (running) {
            try {
                int free = Math.min(config.batchSize(), permits.availablePermits());
                if (free == 0 || dispatch(free).isEmpty()) {
                    Thread.sleep(config.pollInterval());
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                if (!running) {
                    return; // stop() interrupted the wait for a database connection
                }
                LOG.warn("Claim loop error", e);
                sleepQuietly();
            }
        }
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(config.pollInterval());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<Future<?>> dispatch(int max) {
        List<Future<?>> futures = new ArrayList<>();
        int claimable = Math.min(max, permits.availablePermits());
        if (claimable <= 0) {
            return futures;
        }
        for (ClaimedStep claimed : claims.claim(config.workerId(), claimable, config.lease())) {
            permits.acquireUninterruptibly();
            futures.add(virtualThreads.submit(() -> {
                try {
                    process(claimed);
                } finally {
                    permits.release();
                }
            }));
        }
        return futures;
    }

    /** True once the step was claimed more than the cap since it last made progress (see {@code baseAttempt}). */
    private boolean isPoison(StepContext c) {
        return c.attempt() - c.retryState().path("baseAttempt").asInt(0) > config.maxStepClaims();
    }

    /** Runs one claimed step. Errors leave the step IN_FLIGHT so the lease reaper retries it. */
    void process(ClaimedStep claimed) {
        if (abandoned) {
            return;
        }
        long started = System.nanoTime();
        String stateType = null;
        StepOutcome result = null;
        try {
            Optional<StepContext> loaded = steps.load(claimed.id(), claimed.attempt());
            if (loaded.isEmpty()) {
                return;
            }
            StepContext c = loaded.get();
            stateType = c.state().type();
            if (isPoison(c)) {
                LOG.error("Step {} was claimed {} times without progress; failing the execution", c.jobId(), c.attempt());
                transitions.apply(c, new Outcome.Fail("States.Runtime",
                        "Step '" + c.stateName() + "' failed unexpectedly " + config.maxStepClaims() + " times"));
                result = StepOutcome.FAILED;
                return;
            }
            Outcome outcome = executor.execute(
                    c, extra -> steps.extendLease(c.jobId(), c.attempt(), config.lease().plus(extra)));
            if (abandoned) {
                LOG.info("Dropped the result of step {} because the engine is shutting down", claimed.id());
                return;
            }
            transitions.apply(c, outcome);
            result = resultOf(outcome);
        } catch (StaleStepException e) {
            result = StepOutcome.STALE;
            LOG.debug("Dropped stale step {}: {}", claimed.id(), e.getMessage());
        } catch (RuntimeException e) {
            result = StepOutcome.ERROR;
            LOG.error("Step {} failed unexpectedly; it will be retried after its lease expires", claimed.id(), e);
        } finally {
            if (stateType != null && result != null) {
                report(stateType, result, Duration.ofNanos(System.nanoTime() - started));
            }
        }
    }

    private void report(String stateType, StepOutcome result, Duration duration) {
        try {
            listener.stepFinished(stateType, result, duration);
        } catch (RuntimeException e) {
            LOG.warn("Engine listener failed", e);
        }
    }

    private static StepOutcome resultOf(Outcome outcome) {
        return switch (outcome) {
            case Outcome.Next n -> n.caught() == null ? StepOutcome.SUCCEEDED : StepOutcome.CAUGHT;
            case Outcome.End e -> StepOutcome.SUCCEEDED;
            case Outcome.Fail f -> StepOutcome.FAILED;
            case Outcome.Defer d -> d.retried() == null ? StepOutcome.DEFERRED : StepOutcome.RETRIED;
            case Outcome.AwaitToken t -> StepOutcome.DEFERRED;
            case Outcome.Fork f -> StepOutcome.DEFERRED;
        };
    }
}

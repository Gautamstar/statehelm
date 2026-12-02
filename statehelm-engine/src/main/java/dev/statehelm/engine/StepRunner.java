package dev.statehelm.engine;

import dev.statehelm.engine.StepClaimRepository.ClaimedStep;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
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
    private final ExecutorService virtualThreads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits;
    private volatile boolean running;
    private Thread loop;

    StepRunner(StepClaimRepository claims, StepRepository steps, StateExecutor executor,
            TransitionService transitions, EngineConfig config) {
        this.claims = claims;
        this.steps = steps;
        this.executor = executor;
        this.transitions = transitions;
        this.config = config;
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

    @Override
    public void close() {
        stop();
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
        try {
            Optional<StepContext> loaded = steps.load(claimed.id(), claimed.attempt());
            if (loaded.isEmpty()) {
                return;
            }
            StepContext c = loaded.get();
            if (isPoison(c)) {
                LOG.error("Step {} was claimed {} times without progress; failing the execution", c.jobId(), c.attempt());
                transitions.apply(c, new Outcome.Fail("States.Runtime",
                        "Step '" + c.stateName() + "' failed unexpectedly " + config.maxStepClaims() + " times"));
                return;
            }
            Outcome outcome = executor.execute(
                    c, extra -> steps.extendLease(c.jobId(), c.attempt(), config.lease().plus(extra)));
            transitions.apply(c, outcome);
        } catch (StaleStepException e) {
            LOG.debug("Dropped stale step {}: {}", claimed.id(), e.getMessage());
        } catch (RuntimeException e) {
            LOG.error("Step {} failed unexpectedly; it will be retried after its lease expires", claimed.id(), e);
        }
    }
}

package dev.statehelm.app;

import dev.statehelm.engine.ExecutionEngine;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;

/**
 * Drains the engine when the application shuts down. It shares the phase of Spring Boot's graceful
 * HTTP shutdown, so both start together, after readiness has turned false and while the database
 * pool is still open. Bean destruction then closes the engine and, after it, the pool.
 */
final class EngineDrainLifecycle implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(EngineDrainLifecycle.class);

    private final ExecutionEngine engine;
    private final Duration timeout;
    private volatile boolean running;

    EngineDrainLifecycle(ExecutionEngine engine, Duration timeout) {
        this.engine = engine;
        this.timeout = timeout;
    }

    @Override
    public void start() {
        running = true;
    }

    /** Drains on its own thread, because Spring stops the members of a phase one after the other. */
    @Override
    public void stop(Runnable callback) {
        Thread.ofPlatform().name("statehelm-engine-drain").start(() -> {
            try {
                stop();
            } finally {
                callback.run();
            }
        });
    }

    @Override
    public void stop() {
        LOG.info("Engine stopped claiming; waiting up to {} s for running steps", timeout.toSeconds());
        if (engine.drain(timeout)) {
            LOG.info("Engine drained; no claimed step was left behind");
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE;
    }
}

package dev.statehelm.engine;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Returns {@code IN_FLIGHT} steps whose lease has expired (the worker crashed or stalled) to
 * {@code PENDING} so another worker claims them. Candidates are picked with {@code FOR UPDATE SKIP
 * LOCKED}, so several replicas can run a reaper at once without blocking each other or reaping the
 * same row twice. The {@code attempt} counter is left alone because it is counted at claim time.
 */
public final class LeaseReaper implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(LeaseReaper.class);

    private static final int REAP_BATCH_SIZE = 500;

    private static final String REAP_SQL = """
            WITH expired AS (
                SELECT id
                FROM step_jobs
                WHERE status = 'IN_FLIGHT' AND lease_until < NOW()
                ORDER BY lease_until
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            ),
            superseded AS (
                UPDATE task_tokens SET status = 'FAILED'
                WHERE status = 'PENDING' AND step_job_id IN (SELECT id FROM expired)
            )
            UPDATE step_jobs s
            SET status = 'PENDING', lease_until = NULL, worker_id = NULL, available_at = NOW(), updated_at = NOW()
            FROM expired
            WHERE s.id = expired.id
            RETURNING s.id
            """;

    private final JdbcClient jdbc;
    private final EngineConfig config;
    private final TokenTimeoutSweeper tokenSweeper;
    private final ExecutionTimeoutSweeper executionSweeper;
    private final EngineListener listener;
    private ScheduledExecutorService scheduler;

    public LeaseReaper(JdbcClient jdbc, EngineConfig config) {
        this(jdbc, config, null);
    }

    LeaseReaper(JdbcClient jdbc, EngineConfig config, TokenTimeoutSweeper tokenSweeper) {
        this(jdbc, config, tokenSweeper, null, EngineListener.NONE);
    }

    LeaseReaper(JdbcClient jdbc, EngineConfig config, TokenTimeoutSweeper tokenSweeper,
            ExecutionTimeoutSweeper executionSweeper, EngineListener listener) {
        this.executionSweeper = executionSweeper;
        this.listener = listener;
        this.jdbc = jdbc;
        this.config = config;
        this.tokenSweeper = tokenSweeper;
    }

    /** Reaps up to one batch of expired leases and returns the ids that went back to PENDING. */
    public List<UUID> reapOnce() {
        List<UUID> reaped = jdbc.sql(REAP_SQL).param("batchSize", REAP_BATCH_SIZE).query(UUID.class).list();
        if (!reaped.isEmpty()) {
            try {
                listener.leasesExpired(reaped.size());
            } catch (RuntimeException e) {
                LOG.warn("Engine listener failed", e);
            }
        }
        return reaped;
    }

    /** Starts reaping every {@link EngineConfig#reaperInterval()}. */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().name("statehelm-lease-reaper").unstarted(r));
        scheduler.scheduleWithFixedDelay(this::safeReap, 0, config.reaperInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void safeReap() {
        try {
            List<UUID> reaped = reapOnce();
            if (!reaped.isEmpty()) {
                LOG.warn("Reaped {} step(s) with expired leases", reaped.size());
            }
            if (tokenSweeper != null) {
                tokenSweeper.sweep();
            }
            if (executionSweeper != null) {
                executionSweeper.sweep();
            }
        } catch (RuntimeException e) {
            LOG.warn("Lease reaper failed", e);
        }
    }

    /** Stops the periodic reaping. */
    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }
}

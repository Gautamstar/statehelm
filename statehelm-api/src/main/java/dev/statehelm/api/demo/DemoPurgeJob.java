package dev.statehelm.api.demo;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every minute deletes demo-created state machines (never the seeded ones) and executions older than
 * the TTL. Rows are claimed with {@code FOR UPDATE SKIP LOCKED} so replicas never block each other.
 */
public class DemoPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(DemoPurgeJob.class);
    private static final int BATCH = 200;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DemoProperties props;
    private final Clock clock;
    private ScheduledExecutorService scheduler;

    public DemoPurgeJob(JdbcClient jdbc, TransactionTemplate tx, DemoProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** Starts the once-a-minute schedule (bean init method). */
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("demo-purge").daemon().factory());
        scheduler.scheduleWithFixedDelay(this::runSafely, 1, 60, TimeUnit.SECONDS);
    }

    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void runSafely() {
        try {
            int removed = purgeOnce();
            if (removed > 0) {
                log.info("Demo purge removed {} rows", removed);
            }
        } catch (RuntimeException e) {
            log.warn("Demo purge failed: {}", e.getMessage());
        }
    }

    /** Runs one purge pass and returns the number of machines plus executions removed. */
    public int purgeOnce() {
        Timestamp cutoff = Timestamp.from(Instant.now(clock).minus(props.ttl()));
        Integer machines = tx.execute(s -> purgeMachines(cutoff));
        Integer executions = tx.execute(s -> purgeExecutions(cutoff));
        return (machines == null ? 0 : machines) + (executions == null ? 0 : executions);
    }

    private int purgeMachines(Timestamp cutoff) {
        List<String> arns = jdbc.sql("""
                SELECT arn FROM state_machines
                WHERE created_at < :cutoff AND name <> ALL (string_to_array(:seeded, ','))
                ORDER BY created_at LIMIT :lim
                FOR UPDATE SKIP LOCKED
                """).param("cutoff", cutoff).param("seeded", String.join(",", DemoSeeds.NAMES))
                .param("lim", BATCH).query(String.class).list();
        for (String arn : arns) {
            jdbc.sql("DELETE FROM executions WHERE state_machine_arn = :arn").param("arn", arn).update();
            jdbc.sql("UPDATE state_machines SET current_revision_id = NULL WHERE arn = :arn").param("arn", arn).update();
            jdbc.sql("DELETE FROM state_machine_revisions WHERE state_machine_arn = :arn").param("arn", arn).update();
            jdbc.sql("DELETE FROM state_machines WHERE arn = :arn").param("arn", arn).update();
        }
        return arns.size();
    }

    private int purgeExecutions(Timestamp cutoff) {
        return jdbc.sql("""
                DELETE FROM executions WHERE arn IN (
                  SELECT arn FROM executions WHERE started_at < :cutoff
                  ORDER BY started_at LIMIT :lim FOR UPDATE SKIP LOCKED)
                """).param("cutoff", cutoff).param("lim", BATCH).update();
    }
}

package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class LeaseReaperTest {

    private static final String DEF = """
            {"StartAt":"A","States":{"A":{"Type":"Pass","Next":"B"},"B":{"Type":"Succeed"}}}""";

    @Test
    void expiredLeaseGoesBackToPendingAndTheStepCompletesOnAnotherWorker() throws Exception {
        try (var h = new EngineHarness(DEF)) {
            String arn = h.start("{}");
            var claims = new StepClaimRepository(h.jdbc);
            var dead = claims.claim("dead-worker", 1, Duration.ofSeconds(30)).get(0);
            assertThat(dead.attempt()).isEqualTo(1);

            assertThat(h.engine.reaper().reapOnce()).isEmpty(); // lease still valid
            h.jdbc.sql("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second'").update();
            assertThat(h.engine.reaper().reapOnce()).containsExactly(dead.id());

            var row = h.jdbc.sql("SELECT status, worker_id, lease_until, attempt FROM step_jobs").query().singleRow();
            assertThat(row).containsEntry("status", "PENDING").containsEntry("attempt", 1);
            assertThat(row.get("worker_id")).isNull();
            assertThat(row.get("lease_until")).isNull();

            // The dead worker wakes up late: its stale result must be dropped.
            h.engine.runner().process(dead);
            assertThat(h.status(arn)).isEqualTo("RUNNING");

            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(h.jdbc.sql("SELECT max(attempt) FROM step_jobs").query(Integer.class).single()).isEqualTo(2);
        }
    }

    @Test
    void concurrentReapersNeverReapTheSameStepTwice() throws Exception {
        try (var h = new EngineHarness(DEF)) {
            for (int i = 0; i < 300; i++) {
                h.jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, state_name, input_json, status, lease_until)
                        SELECT arn, 'A', '{}'::jsonb, 'IN_FLIGHT', NOW() - INTERVAL '1 minute'
                        FROM (SELECT :a AS arn) x
                        """).param("a", h.start("{}")).update();
            }
            // Each start() also created a PENDING job; only the 300 expired IN_FLIGHT rows are reapable.
            int reapers = 6;
            ExecutorService pool = Executors.newFixedThreadPool(reapers);
            List<Future<List<UUID>>> futures = new ArrayList<>();
            for (int i = 0; i < reapers; i++) {
                Callable<List<UUID>> task = () -> {
                    List<UUID> mine = new ArrayList<>();
                    List<UUID> batch;
                    var reaper = new LeaseReaper(TestDb.jdbc(), h.config);
                    while (!(batch = reaper.reapOnce()).isEmpty()) {
                        mine.addAll(batch);
                    }
                    return mine;
                };
                futures.add(pool.submit(task));
            }
            List<UUID> all = new ArrayList<>();
            for (var f : futures) {
                all.addAll(f.get());
            }
            pool.shutdown();
            assertThat(all).hasSize(300).doesNotHaveDuplicates();
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status = 'IN_FLIGHT'").query(Integer.class).single()).isZero();
        }
    }
}

package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.engine.ExecutionEngine.StepCounts;
import dev.statehelm.targets.InvocationResult;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EngineListenerTest {

    /** Records every callback, then throws: a broken listener must not affect the engine. */
    private static final class Recorder implements EngineListener {
        final List<String> steps = new CopyOnWriteArrayList<>();
        final AtomicInteger expired = new AtomicInteger();

        @Override
        public void stepFinished(String stateType, StepOutcome outcome, Duration duration) {
            assertThat(duration).isPositive();
            steps.add(stateType + " " + outcome);
            throw new IllegalStateException("listener bug");
        }

        @Override
        public void leasesExpired(int count) {
            expired.addAndGet(count);
            throw new IllegalStateException("listener bug");
        }
    }

    private final Recorder recorder = new Recorder();

    private void run(EngineHarness h, String arn) throws Exception {
        try (var engine = new ExecutionEngine(TestDb.dataSource(), h.invoker, h.config, recorder)) {
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while ("RUNNING".equals(h.status(arn)) && System.nanoTime() < deadline) {
                if (engine.runner().runOnce() == 0) {
                    Thread.sleep(50);
                }
            }
        }
    }

    @Test
    void everyRunOfAStepIsReportedWithItsStateTypeAndOutcome() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"W","States":{
                  "W":{"Type":"Wait","Seconds":1,"Next":"T"},
                  "T":{"Type":"Task","Resource":"https://example.test/x","Next":"Never",
                       "Retry":[{"ErrorEquals":["Flaky"],"IntervalSeconds":1,"MaxAttempts":1}],
                       "Catch":[{"ErrorEquals":["States.ALL"],"Next":"P"}]},
                  "Never":{"Type":"Succeed"},
                  "P":{"Type":"Parallel","Next":"F","Branches":[
                       {"StartAt":"B","States":{"B":{"Type":"Pass","End":true}}}]},
                  "F":{"Type":"Fail","Error":"Boom"}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Failure("Flaky", "nope");
            String arn = h.start("{}");
            run(h, arn);
            assertThat(h.status(arn)).isEqualTo("FAILED");
            assertThat(recorder.steps).containsExactly(
                    "Wait DEFERRED", "Wait SUCCEEDED",
                    "Task RETRIED", "Task CAUGHT",
                    "Parallel DEFERRED", "Pass SUCCEEDED",
                    "Fail FAILED");
        }
    }

    @Test
    void reapedLeasesAreReportedAndStepsAreCounted() {
        try (var h = new EngineHarness("{\"StartAt\":\"S\",\"States\":{\"S\":{\"Type\":\"Succeed\"}}}")) {
            for (int i = 0; i < 5; i++) {
                h.start("{}");
            }
            assertThat(h.engine.countSteps()).isEqualTo(new StepCounts(5, 0));

            var claimed = new StepClaimRepository(h.jdbc).claim("dead", 2, Duration.ofSeconds(30));
            assertThat(claimed).hasSize(2);
            assertThat(h.engine.countSteps()).isEqualTo(new StepCounts(3, 2));

            // A step scheduled for later (Wait, Retry backoff) is PENDING but not due.
            h.jdbc.sql("""
                    UPDATE step_jobs SET available_at = NOW() + INTERVAL '1 hour'
                    WHERE id = (SELECT id FROM step_jobs WHERE status = 'PENDING' LIMIT 1)""").update();
            assertThat(h.engine.countSteps()).isEqualTo(new StepCounts(2, 2));

            try (var engine = new ExecutionEngine(TestDb.dataSource(), h.invoker, h.config, recorder)) {
                assertThat(engine.reaper().reapOnce()).isEmpty();
                assertThat(recorder.expired).hasValue(0);
                h.jdbc.sql("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second' WHERE status = 'IN_FLIGHT'").update();
                assertThat(engine.reaper().reapOnce()).hasSize(2);
                assertThat(recorder.expired).hasValue(2);
            }
            assertThat(h.engine.countSteps()).isEqualTo(new StepCounts(4, 0));
        }
    }
}

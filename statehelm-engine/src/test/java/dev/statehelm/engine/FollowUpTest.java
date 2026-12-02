package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.targets.InvocationResult;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Heartbeat deadlines, state machine TimeoutSeconds and pinned-revision starts. */
class FollowUpTest {

    private static final String HEARTBEAT_TASK = """
            {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken",
             "TimeoutSeconds":600,"HeartbeatSeconds":30,"ResultPath":"$.r","Next":"C",
             "Catch":[{"ErrorEquals":["States.Timeout"],"ResultPath":"$.err","Next":"C"}]},
             "C":{"Type":"Pass","End":true}}}""";

    private static String heartbeatDeadlineState(EngineHarness h, String token) {
        return h.jdbc.sql("SELECT CASE WHEN heartbeat_deadline IS NULL THEN 'none' WHEN heartbeat_deadline < NOW() THEN 'past' ELSE 'future' END FROM task_tokens WHERE token = :t")
                .param("t", token).query(String.class).single();
    }

    private static String parkOnToken(EngineHarness h, String arn) {
        h.invoker.handler = r -> new InvocationResult.WaitingForToken();
        h.engine.runner().runOnce();
        return h.invoker.requests.get(0).taskToken();
    }

    @Test
    void heartbeatDeadlineIsSetAndPushedForward() throws Exception {
        try (var h = new EngineHarness(HEARTBEAT_TASK)) {
            String arn = h.start("{}");
            String token = parkOnToken(h, arn);
            assertThat(heartbeatDeadlineState(h, token)).isEqualTo("future");
            h.jdbc.sql("UPDATE task_tokens SET heartbeat_deadline = NOW() + INTERVAL '1 second'").update();
            h.engine.sendTaskHeartbeat(token);
            long secs = h.jdbc.sql("SELECT EXTRACT(EPOCH FROM heartbeat_deadline - NOW())::bigint FROM task_tokens").query(Long.class).single();
            assertThat(secs).isBetween(25L, 30L);
        }
    }

    @Test
    void missedHeartbeatTimesOutAndCatchRuns() throws Exception {
        try (var h = new EngineHarness(HEARTBEAT_TASK)) {
            String arn = h.start("{}");
            String token = parkOnToken(h, arn);
            h.jdbc.sql("UPDATE task_tokens SET heartbeat_deadline = NOW() - INTERVAL '1 second'").update();
            assertThat(h.engine.sweepTokenTimeouts()).isEqualTo(1);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat((String) h.execution(arn).get("output")).contains("States.Timeout");
            assertThat(h.jdbc.sql("SELECT status FROM task_tokens WHERE token = :t").param("t", token).query(String.class).single())
                    .isEqualTo("TIMED_OUT");
        }
    }

    @Test
    void tokenWithoutHeartbeatSecondsHasNoHeartbeatDeadline() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken","TimeoutSeconds":60,"End":true}}}""")) {
            String arn = h.start("{}");
            String token = parkOnToken(h, arn);
            assertThat(heartbeatDeadlineState(h, token)).isEqualTo("none");
            h.engine.sendTaskHeartbeat(token);
            assertThat(heartbeatDeadlineState(h, token)).isEqualTo("none");
        }
    }

    @Test
    void stateMachineTimeoutEndsExecutionTimedOutAndCancelsWork() throws Exception {
        try (var h = new EngineHarness("""
                {"TimeoutSeconds":60,"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken","TimeoutSeconds":600,"End":true}}}""")) {
            String arn = h.start("{}");
            String token = parkOnToken(h, arn);
            assertThat(h.engine.sweepExecutionTimeouts()).isZero(); // not overdue yet
            h.jdbc.sql("UPDATE executions SET started_at = NOW() - INTERVAL '120 seconds'").update();
            assertThat(h.engine.sweepExecutionTimeouts()).isEqualTo(1);
            assertThat(h.status(arn)).isEqualTo("TIMED_OUT");
            assertThat(h.eventTypes(arn)).endsWith("ExecutionTimedOut");
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status <> 'DONE'").query(Long.class).single()).isZero();
            assertThat(h.jdbc.sql("SELECT status FROM task_tokens WHERE token = :t").param("t", token).query(String.class).single())
                    .isEqualTo("FAILED");
            assertThat(h.engine.sweepExecutionTimeouts()).isZero(); // idempotent
        }
    }

    @Test
    void startExecutionUsesTheRevisionAndArnItWasGiven() throws Exception {
        String def = "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
        try (var h = new EngineHarness(def)) {
            UUID pinned = h.jdbc.sql("SELECT revision_id FROM state_machine_revisions").query(UUID.class).single();
            UUID newer = UUID.randomUUID();
            h.jdbc.sql("INSERT INTO state_machine_revisions (revision_id, state_machine_arn, definition_json) VALUES (:r, :a, CAST(:d AS jsonb))")
                    .param("r", newer).param("a", EngineHarness.SM_ARN).param("d", def).update();
            h.jdbc.sql("UPDATE state_machines SET current_revision_id = :r").param("r", newer).update();
            String arn = EngineHarness.SM_ARN.replace(":stateMachine:", ":execution:") + ":pinned";
            var started = h.engine.startExecution(EngineHarness.SM_ARN, "pinned", "{}", pinned, arn);
            assertThat(started.executionArn()).isEqualTo(arn);
            assertThat(h.jdbc.sql("SELECT revision_id FROM executions WHERE arn = :a").param("a", arn).query(UUID.class).single())
                    .isEqualTo(pinned);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void awaitCompletionReturnsTheTerminalRow() throws Exception {
        try (var h = new EngineHarness("{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"Result\":{\"ok\":true},\"End\":true}}}")) {
            h.engine.runner().start();
            String arn = h.start("{}");
            var r = h.engine.awaitCompletion(arn);
            assertThat(r.status()).isEqualTo("SUCCEEDED");
            assertThat(Json.parse(r.output())).isEqualTo(Json.parse("{\"ok\":true}"));
            assertThat(r.stopDate()).isNotNull();
        }
    }
}

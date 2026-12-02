package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.statehelm.targets.InvocationResult;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Regression tests for the M2 audit findings: early callbacks, token timeouts, poison steps, permits. */
class AuditFixesTest {

    private static final String TOKEN_TASK = """
            {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken",
             %s "ResultPath":"$.r","End":true}}}""";

    private static String tokenTask(String extra) {
        return TOKEN_TASK.formatted(extra);
    }

    private static String stepStatus(EngineHarness h) {
        return h.jdbc.sql("SELECT status FROM step_jobs").query(String.class).single();
    }

    private static String tokenStatus(EngineHarness h, String token) {
        return h.jdbc.sql("SELECT status FROM task_tokens WHERE token = :t").param("t", token).query(String.class).single();
    }

    private static void expireToken(EngineHarness h) {
        h.jdbc.sql("UPDATE task_tokens SET timeout_deadline = NOW() - INTERVAL '1 second' WHERE status = 'PENDING'").update();
    }

    @Test
    void callbackDuringInvocationIsAppliedInsteadOfLost() throws Exception {
        try (var h = new EngineHarness(tokenTask(""))) {
            h.invoker.handler = r -> {
                h.engine.sendTaskSuccess(r.taskToken(), "{\"v\":2}"); // target answers before the POST returns
                return new InvocationResult.WaitingForToken();
            };
            String arn = h.start("{\"a\":1}");
            h.engine.runner().runOnce();
            assertThat(h.status(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse((String) h.execution(arn).get("output"))).isEqualTo(Json.parse("{\"a\":1,\"r\":{\"v\":2}}"));
            assertThat(tokenStatus(h, h.invoker.requests.get(0).taskToken())).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void earlyFailureCallbackHonoursCatch() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken",
                 "Catch":[{"ErrorEquals":["Boom"],"Next":"C"}],"Next":"C"},"C":{"Type":"Pass","End":true}}}""")) {
            h.invoker.handler = r -> {
                h.engine.sendTaskFailure(r.taskToken(), "Boom", "bad");
                return new InvocationResult.WaitingForToken();
            };
            String arn = h.start("{}");
            h.engine.runner().runOnce();
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void unknownTokenIsStillInvalid() throws Exception {
        try (var h = new EngineHarness(tokenTask(""))) {
            assertThatThrownBy(() -> h.engine.sendTaskSuccess("nope", "1"))
                    .isInstanceOf(EngineException.class).hasMessageContaining("not valid");
        }
    }

    @Test
    void overdueTokenTimesOutAndCatchRuns() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken","TimeoutSeconds":60,"Next":"C",
                 "Catch":[{"ErrorEquals":["States.Timeout"],"ResultPath":"$.err","Next":"C"}]},"C":{"Type":"Pass","End":true}}}""")) {
            h.invoker.handler = r -> new InvocationResult.WaitingForToken();
            String arn = h.start("{}");
            h.engine.runner().runOnce();
            String token = h.invoker.requests.get(0).taskToken();
            assertThat(h.engine.sweepTokenTimeouts()).isZero(); // not due yet
            expireToken(h);
            assertThat(h.engine.sweepTokenTimeouts()).isEqualTo(1);
            assertThat(tokenStatus(h, token)).isEqualTo("TIMED_OUT");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse((String) h.execution(arn).get("output")).path("err").path("Error").asText())
                    .isEqualTo("States.Timeout");
            assertThatThrownBy(() -> h.engine.sendTaskSuccess(token, "1")).isInstanceOf(EngineException.class);
        }
    }

    @Test
    void overdueTokenWithoutCatchFailsTheExecution() throws Exception {
        try (var h = new EngineHarness(tokenTask(""))) {
            h.invoker.handler = r -> new InvocationResult.WaitingForToken();
            String arn = h.start("{}");
            h.engine.runner().runOnce();
            expireToken(h);
            h.engine.reaper().start(); // the scheduled reaper runs the sweep
            try {
                long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while ("RUNNING".equals(h.status(arn)) && System.nanoTime() < end) {
                    Thread.sleep(50);
                }
            } finally {
                h.engine.reaper().close();
            }
            assertThat(h.status(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn).get("error")).isEqualTo("States.Timeout");
        }
    }

    @Test
    void retriedAndReapedStepsSupersedeTheirOldTokens() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken",
                 "Retry":[{"ErrorEquals":["Flaky"],"IntervalSeconds":1,"MaxAttempts":2}],"End":true}}}""")) {
            AtomicReference<String> first = new AtomicReference<>();
            h.invoker.handler = r -> {
                first.compareAndSet(null, r.taskToken());
                return new InvocationResult.Failure("Flaky", "x");
            };
            h.start("{}");
            h.engine.runner().runOnce();
            assertThat(tokenStatus(h, first.get())).isEqualTo("FAILED"); // superseded by the retry

            h.jdbc.sql("UPDATE step_jobs SET available_at = NOW()").update();
            h.invoker.handler = r -> {
                h.jdbc.sql("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second'").update();
                h.engine.reaper().reapOnce(); // the lease is lost mid-invocation
                return new InvocationResult.WaitingForToken();
            };
            h.engine.runner().runOnce();
            String second = h.invoker.requests.get(1).taskToken();
            assertThat(tokenStatus(h, second)).isEqualTo("FAILED");
        }
    }

    @Test
    void heartbeatRequiresAWaitingStepOnThatToken() throws Exception {
        try (var h = new EngineHarness(tokenTask(""))) {
            AtomicReference<Throwable> during = new AtomicReference<>();
            h.invoker.handler = r -> {
                try {
                    h.engine.sendTaskHeartbeat(r.taskToken());
                } catch (RuntimeException e) {
                    during.set(e);
                }
                return new InvocationResult.WaitingForToken();
            };
            h.start("{}");
            h.engine.runner().runOnce();
            assertThat(during.get()).isInstanceOf(EngineException.class).hasMessageContaining("not valid");
            h.engine.sendTaskHeartbeat(h.invoker.requests.get(0).taskToken()); // now WAITING_TOKEN: accepted
        }
    }

    @Test
    void poisonStepFailsTheExecutionAfterTheClaimCap() throws Exception {
        var cfg = EngineConfig.defaults().withWorkerId("w").withMaxStepClaims(3);
        try (var h = new EngineHarness("{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}", cfg)) {
            String arn = h.start("{}");
            var claims = new StepClaimRepository(h.jdbc);
            for (int i = 0; i < 3; i++) {
                claims.claim("dead", 1, Duration.ofSeconds(30));
                h.jdbc.sql("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second'").update();
                h.engine.reaper().reapOnce();
            }
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            h.engine.runner().runOnce(); // fourth claim exceeds the cap
            assertThat(h.status(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn).get("error")).isEqualTo("States.Runtime");
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status <> 'DONE'").query(Integer.class).single()).isZero();
        }
    }

    @Test
    void legitimateRetriesDoNotCountTowardsThePoisonCap() throws Exception {
        var cfg = EngineConfig.defaults().withWorkerId("w").withMaxStepClaims(2);
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test","End":true,
                 "Retry":[{"ErrorEquals":["Flaky"],"IntervalSeconds":1,"MaxAttempts":6}]}}}""", cfg)) {
            int[] calls = {0};
            h.invoker.handler = r -> ++calls[0] < 6
                    ? new InvocationResult.Failure("Flaky", "x") : new InvocationResult.Success("\"ok\"");
            String arn = h.start("{}");
            for (int i = 0; i < 6; i++) {
                h.engine.runner().runOnce();
                h.jdbc.sql("UPDATE step_jobs SET available_at = NOW() WHERE status = 'PENDING'").update();
            }
            assertThat(h.status(arn)).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void transientDatabaseErrorsAreNotTurnedIntoExecutionFailures() throws Exception {
        try (var h = new EngineHarness(tokenTask(""))) {
            String arn = h.start("{}");
            h.jdbc.sql("ALTER TABLE task_tokens RENAME TO task_tokens_x").update();
            try {
                h.engine.runner().runOnce();
            } finally {
                h.jdbc.sql("ALTER TABLE task_tokens_x RENAME TO task_tokens").update();
            }
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            assertThat(stepStatus(h)).isEqualTo("IN_FLIGHT"); // left for the reaper
        }
    }

    @Test
    void claimsNoMoreRowsThanFreePermits() throws Exception {
        var cfg = new EngineConfig("w", 20, 2, Duration.ofSeconds(30), Duration.ofMillis(50),
                Duration.ofSeconds(60), Duration.ofSeconds(10), 10);
        try (var h = new EngineHarness("{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}", cfg)) {
            for (int i = 0; i < 5; i++) {
                h.start("{}");
            }
            assertThat(h.engine.runner().runOnce()).isEqualTo(2);
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status = 'PENDING'").query(Integer.class).single())
                    .isEqualTo(3);
        }
    }
}

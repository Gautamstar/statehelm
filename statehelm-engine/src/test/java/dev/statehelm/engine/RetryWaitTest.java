package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.targets.InvocationResult;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RetryWaitTest {

    private static void fastForward(EngineHarness h) {
        h.jdbc.sql("UPDATE step_jobs SET available_at = NOW() WHERE status = 'PENDING'").update();
    }

    private static double secondsUntilAvailable(EngineHarness h) {
        return h.jdbc.sql("SELECT EXTRACT(EPOCH FROM (available_at - NOW())) FROM step_jobs WHERE status = 'PENDING'")
                .query(Double.class).single();
    }

    @Test
    void waitParksTheStepInTheDatabaseInsteadOfSleeping() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"W","States":{"W":{"Type":"Wait","Seconds":3600,"Next":"S"},"S":{"Type":"Succeed"}}}""")) {
            String arn = h.start("{\"k\":1}");
            assertThat(h.engine.runner().runOnce()).isEqualTo(1);
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            assertThat(secondsUntilAvailable(h)).isBetween(3500.0, 3601.0);
            assertThat(h.engine.runner().runOnce()).isZero();
            fastForward(h);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(h.execution(arn).get("output")).isEqualTo("{\"k\": 1}");
            assertThat(h.eventTypes(arn).stream().filter(t -> t.equals("WaitStateEntered")).count()).isEqualTo(1);
        }
    }

    @Test
    void waitSupportsSecondsPathTimestampAndPastTimestamps() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"P","States":{
                 "P":{"Type":"Wait","SecondsPath":"$.s","Next":"T"},
                 "T":{"Type":"Wait","TimestampPath":"$.ts","Next":"Past"},
                 "Past":{"Type":"Wait","Timestamp":"2001-01-01T00:00:00Z","End":true}}}""")) {
            String arn = h.start("{\"s\":100,\"ts\":\"2999-01-01T00:00:00Z\"}");
            h.engine.runner().runOnce();
            assertThat(secondsUntilAvailable(h)).isBetween(90.0, 101.0);
            fastForward(h);
            h.engine.runner().runOnce(); // completes P, creates T
            h.engine.runner().runOnce(); // T parks until 2999
            assertThat(secondsUntilAvailable(h)).isGreaterThan(1_000_000_000.0);
            fastForward(h);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED"); // Past wait does not park at all
        }
    }

    @Test
    void retryBacksOffThenSucceeds() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test","End":true,
                 "Retry":[{"ErrorEquals":["Flaky"],"IntervalSeconds":10,"BackoffRate":2.0,"MaxAttempts":3}]}}}""")) {
            AtomicInteger calls = new AtomicInteger();
            h.invoker.handler = r -> calls.incrementAndGet() < 3
                    ? new InvocationResult.Failure("Flaky", "try again")
                    : new InvocationResult.Success("\"ok\"");
            String arn = h.start("{}");
            h.engine.runner().runOnce();
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            assertThat(secondsUntilAvailable(h)).isBetween(8.0, 10.5);
            fastForward(h);
            h.engine.runner().runOnce();
            assertThat(secondsUntilAvailable(h)).isBetween(18.0, 20.5); // 10 * 2^1
            fastForward(h);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(calls.get()).isEqualTo(3);
            assertThat(h.eventTypes(arn).stream().filter(t -> t.equals("TaskFailed")).count()).isEqualTo(2);
            assertThat(h.eventTypes(arn).stream().filter(t -> t.equals("TaskStateEntered")).count()).isEqualTo(1);
        }
    }

    @Test
    void exhaustedRetriesFallThroughToCatchAndThenFail() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{
                 "T":{"Type":"Task","Resource":"https://x.test","Next":"Done",
                  "Retry":[{"ErrorEquals":["States.ALL"],"IntervalSeconds":1,"MaxAttempts":1}],
                  "Catch":[{"ErrorEquals":["Custom"],"ResultPath":"$.err","Next":"Handler"}]},
                 "Handler":{"Type":"Pass","End":true},
                 "Done":{"Type":"Succeed"}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Failure("Custom", "bad");
            String arn = h.start("{\"keep\":true}");
            h.engine.runner().runOnce();
            fastForward(h);
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(h.invoker.requests).hasSize(2);
            assertThat(Json.parse((String) h.execution(arn).get("output")))
                    .isEqualTo(Json.parse("{\"keep\":true,\"err\":{\"Error\":\"Custom\",\"Cause\":\"bad\"}}"));
        }
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test","End":true,
                 "Catch":[{"ErrorEquals":["Other"],"Next":"T"}]}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Failure("Custom", "bad");
            String arn = h.start("{}");
            assertThat(h.runToEnd(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn)).containsEntry("error", "Custom");
        }
    }

    @Test
    void timeoutSecondsCutsOffASlowTargetAndIsCatchable() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{
                 "T":{"Type":"Task","Resource":"https://slow.test","TimeoutSeconds":1,"End":true,
                  "Catch":[{"ErrorEquals":["States.Timeout"],"Next":"Recovered"}]},
                 "Recovered":{"Type":"Pass","Result":"recovered","End":true}}}""")) {
            h.invoker.handler = r -> {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new InvocationResult.Success("1");
            };
            String arn = h.start("{}");
            long t0 = System.nanoTime();
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(4000);
            assertThat(h.execution(arn).get("output")).isEqualTo("\"recovered\"");
        }
    }

    @Test
    void waitForTaskTokenParksUntilSendTaskSuccess() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test.waitForTaskToken",
                 "Parameters":{"token.$":"$$.Task.Token"},"ResultPath":"$.r","End":true}}}""")) {
            h.invoker.handler = r -> new InvocationResult.WaitingForToken();
            String arn = h.start("{\"a\":1}");
            h.engine.runner().runOnce();
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            String token = h.invoker.requests.get(0).taskToken();
            assertThat(token).isNotBlank();
            assertThat(Json.parse(h.invoker.requests.get(0).payloadJson()).path("token").asText()).isEqualTo(token);
            assertThat(h.invoker.requests.get(0).resource()).isEqualTo("https://x.test");
            assertThat(h.jdbc.sql("SELECT status FROM step_jobs").query(String.class).single()).isEqualTo("WAITING_TOKEN");
            h.engine.sendTaskSuccess(token, "{\"v\":2}");
            assertThat(h.status(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse((String) h.execution(arn).get("output"))).isEqualTo(Json.parse("{\"a\":1,\"r\":{\"v\":2}}"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.engine.sendTaskSuccess(token, "1"))
                    .isInstanceOf(EngineException.class);
        }
    }
}
